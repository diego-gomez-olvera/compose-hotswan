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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The session's first save, without a full leg.
 *
 * If [HotReloadIosTask.promoteBaselineFingerprint] (the framework copy) were the only writer of a gate
 * baseline, a session that had never warm-restarted would read every declaration as `added`, refuse, and
 * pay a full leg, which as a warm restart then latches `delta-superseded` for the rest of the app
 * process's life. [HotReloadIosTask.seedBaselineFromInstalledBuild] seeds the shard from the manifest of
 * the build the simulator has installed.
 *
 * The risk lives in one admission test ([iosBaselineSeedSource]): a manifest newer than the app's install
 * describes output the running image does not contain, and seeding from it would record an un-shipped
 * edit as installed. Every test below fails if that test, or the "never advance a live baseline" rule,
 * is relaxed.
 */
class IosBaselineSeedTest {

  // ── 1. the admission test, pinned with literals, not by iterating what the code happens to do ──

  private fun tmpDir(): File = createTempDirectory()

  private fun manifestAt(dir: File, millis: Long): File =
    File(dir, MANIFEST_NAME).also {
      it.writeText("{}")
      assertTrue(it.setLastModified(millis))
    }

  /** A snapshot as the IDE writes it: [sourceMillis] in the stamp, [writtenMillis] as the copy's mtime. */
  private fun snapshotAt(dir: File, sourceMillis: Long, writtenMillis: Long): File =
    File(dir, MANIFEST_NAME + PREBUILD_MANIFEST_SUFFIX).also {
      it.writeText("{}")
      assertTrue(it.setLastModified(writtenMillis))
      File(dir, MANIFEST_NAME + PREBUILD_MANIFEST_SUFFIX + PREBUILD_STAMP_SUFFIX)
        .writeText(sourceMillis.toString())
    }

  @Test
  fun `the LIVE manifest seeds when it predates the install`() {
    val dir = tmpDir()
    val manifest = manifestAt(dir, 1_000_000L)
    assertEquals(
      "no compile has happened since the app was installed ⇒ the manifest IS the installed image",
      manifest,
      iosBaselineSeedSource(manifest, installedAtMillis = 2_000_000L),
    )
  }

  @Test
  fun `a manifest NEWER than the install is REFUSED — this is the silent-stale guard`() {
    val dir = tmpDir()
    val manifest = manifestAt(dir, 3_000_000L)
    // Without the `<= installedAtMillis` filter in `iosBaselineSeedSource` this would return the
    // manifest, i.e. the reload would record its own un-shipped edit as installed.
    assertNull(
      "a manifest written AFTER the app was installed is positive evidence that the installed image " +
        "does not contain its output — seeding from it is the green-over-stale-screen defect",
      iosBaselineSeedSource(manifest, installedAtMillis = 2_000_000L),
    )
  }

  @Test
  fun `the SNAPSHOT seeds when the live manifest was rewritten by this reload`() {
    val dir = tmpDir()
    val manifest = manifestAt(dir, 3_000_000L) // this reload's own compile
    // The IDE copied the last completed build (source 1_000_000) at 2_500_000, i.e. after the install.
    val snapshot = snapshotAt(dir, sourceMillis = 1_000_000L, writtenMillis = 2_500_000L)
    assertEquals(
      "the edited module's only candidate is the pre-build snapshot",
      snapshot,
      iosBaselineSeedSource(manifest, installedAtMillis = 2_000_000L),
    )
  }

  @Test
  fun `a snapshot whose SOURCE post-dates the install is REFUSED`() {
    val dir = tmpDir()
    val manifest = manifestAt(dir, 4_000_000L)
    snapshotAt(dir, sourceMillis = 3_000_000L, writtenMillis = 3_500_000L)
    assertNull(
      "both candidates describe compiles the installed image cannot contain",
      iosBaselineSeedSource(manifest, installedAtMillis = 2_000_000L),
    )
  }

  @Test
  fun `a snapshot WRITTEN BEFORE the install is REFUSED — it outlived a rebuild`() {
    // A snapshot left behind by an earlier reload can have a source mtime that still predates the new
    // install, so a source-only rule would admit it while it describes a build the freshly installed
    // app is not.
    val dir = tmpDir()
    val manifest = manifestAt(dir, 4_000_000L)
    snapshotAt(dir, sourceMillis = 1_000_000L, writtenMillis = 1_500_000L)
    assertNull(
      "taken BEFORE the app was installed, so a compile may have happened between it and the link — " +
        "`sourceMillis <= installedAt` alone is not the invariant",
      iosBaselineSeedSource(manifest, installedAtMillis = 2_000_000L),
    )
  }

  @Test
  fun `a snapshot with no stamp is REFUSED rather than guessed at`() {
    val dir = tmpDir()
    val manifest = manifestAt(dir, 4_000_000L)
    snapshotAt(dir, sourceMillis = 1_000_000L, writtenMillis = 2_500_000L)
    assertTrue(File(dir, MANIFEST_NAME + PREBUILD_MANIFEST_SUFFIX + PREBUILD_STAMP_SUFFIX).delete())
    assertNull(
      "without the source clock nothing here can say which compile it describes",
      iosBaselineSeedSource(manifest, installedAtMillis = 2_000_000L),
    )
  }

  @Test
  fun `the LIVE manifest wins over an admissible snapshot (it is the more accurate of the two)`() {
    val dir = tmpDir()
    val manifest = manifestAt(dir, 1_900_000L)
    snapshotAt(dir, sourceMillis = 1_000_000L, writtenMillis = 2_500_000L)
    assertEquals(
      "no compile since the install ⇒ the live manifest IS the installed build",
      manifest,
      iosBaselineSeedSource(manifest, installedAtMillis = 2_000_000L),
    )
  }

  @Test
  fun `an unreadable install clock refuses everything`() {
    val dir = tmpDir()
    val manifest = manifestAt(dir, 1_000L)
    assertNull("0 is not a clock reading", iosBaselineSeedSource(manifest, installedAtMillis = 0L))
    assertNull("nor is a negative one", iosBaselineSeedSource(manifest, installedAtMillis = -1L))
  }

  @Test
  fun `an absent manifest and an absent snapshot seed nothing`() {
    val dir = tmpDir()
    assertNull(
      iosBaselineSeedSource(File(dir, MANIFEST_NAME), installedAtMillis = 9_000_000L),
    )
  }

  // ── 1b. which clock the install is read from ──

  @Test
  fun `the install stamp is the app's own Mach-O, never the bundle directory`() {
    // `simctl install` of a bundle that was not rebuilt moves the `.app` directory's mtime while the
    // binary inside it keeps its real link time. Against the directory, a manifest compiled between the
    // two (an edit the installed image does not contain) reads as admissible; against the binary it is
    // refused.
    val bundle = File(createTempDirectory(), "Example.app").apply { mkdirs() }
    val binary = File(bundle, "Example").apply { writeText("macho") }
    assertTrue(binary.setLastModified(21_05_01_000L))
    assertTrue(bundle.setLastModified(21_06_42_000L))

    assertEquals("the Mach-O is `<X>.app/<X>`", binary, iosAppBundleImage(bundle))

    val dir = tmpDir()
    val manifest = manifestAt(dir, 21_05_23_000L)
    assertNull(
      "read off the BINARY the seed is refused, which is the true answer",
      iosBaselineSeedSource(manifest, installedAtMillis = iosAppBundleImage(bundle)!!.lastModified()),
    )
    assertEquals(
      "…and read off the DIRECTORY it would have been admitted — the defect this literal pins out",
      manifest,
      iosBaselineSeedSource(manifest, installedAtMillis = bundle.lastModified()),
    )
  }

  @Test
  fun `a bundle whose executable cannot be named REFUSES rather than falling back`() {
    val notAnApp = File(createTempDirectory(), "Example").apply { mkdirs() }
    assertNull("not a `.app` wrapper", iosAppBundleImage(notAnApp))
    val emptyApp = File(createTempDirectory(), "Other.app").apply { mkdirs() }
    assertNull("no `<X>.app/<X>` inside", iosAppBundleImage(emptyApp))
  }

  // ── 2. "never advance a live baseline": the promote-with-retry rule, kept ──

  private val liveShard = "# head\napp.Home()\tH1\n"

  @Test
  fun `a shard the gate can read is NEVER seeded`() {
    // Fails if `iosBaselineShardIsSeedable` returns `true` unconditionally. A socket install is
    // process-lifetime, so only a full promote may advance a baseline the gate reads.
    assertFalse(
      "the shard has fp rows and its container record names this install — the gate reads it, so the seed " +
        "must not touch it",
      iosBaselineShardIsSeedable(
        shardText = liveShard,
        sidecarText = "SIM-A\tCONTAINER-A\t${baselineShardDigest(liveShard)}\n",
        udid = "SIM-A",
        containerId = "CONTAINER-A",
        launchText = mergeLaunchRecord(null, "SIM-A", baselineShardDigest(liveShard), launchStamp = null),
        currentLaunchStamp = 1_000L,
      ),
    )
  }

  @Test
  fun `a shard a FULL promoted in an earlier launch is seedable, and one in this launch is not`() {
    withLaunchWitness {
      val launch = mergeLaunchRecord(null, "SIM-A", baselineShardDigest(liveShard), launchStamp = 1_000L)
      fun seedable(now: Long) = iosBaselineShardIsSeedable(
        shardText = liveShard,
        sidecarText = "SIM-A\tCONTAINER-A\t${baselineShardDigest(liveShard)}\n",
        udid = "SIM-A",
        containerId = "CONTAINER-A",
        launchText = launch,
        currentLaunchStamp = now,
      )
      assertTrue("relaunched: the app runs the installed build, so the gate drops the shard", seedable(now = 2_000L))
      assertFalse("the same launch: the gate reads it, so the seed must not touch it", seedable(now = 1_000L))
    }
  }

  @Test
  fun `an absent, blank or signature-only shard is seedable`() {
    assertTrue("absent", iosBaselineShardIsSeedable(null, null, "SIM-A", "CONTAINER-A", null, 0L))
    assertTrue("blank", iosBaselineShardIsSeedable("   ", null, "SIM-A", "CONTAINER-A", null, 0L))
    assertTrue(
      "a shard holding only `@sig:` rows contributes NO `key -> fp` to the diff, so the gate reads no " +
        "baseline out of it",
      iosBaselineShardIsSeedable(
        "# head\n${BASELINE_SIGNATURE_KEY_PREFIX}app.Home()\tS1\n",
        null,
        "SIM-A",
        "CONTAINER-A",
        null,
        0L,
      ),
    )
  }

  @Test
  fun `a shard promoted under a DIFFERENT install is seedable (the gate already drops it)`() {
    assertTrue(
      "an out-of-band reinstall makes the shard untrusted — re-seeding it advances nothing, because " +
        "nothing is allowed to read it",
      iosBaselineShardIsSeedable(
        shardText = liveShard,
        sidecarText = "SIM-A\tOLD-CONTAINER\t${baselineShardDigest(liveShard)}\n",
        udid = "SIM-A",
        containerId = "CONTAINER-A",
        launchText = mergeLaunchRecord(null, "SIM-A", baselineShardDigest(liveShard), launchStamp = null),
        currentLaunchStamp = 1_000L,
      ),
    )
  }

  // ── 3. end to end on a real task: the shard appears, and the refusal leaves it empty ──

  @Test
  fun `the task seeds an empty shard from the pre-build snapshot, and never from the edit`() {
    val app = ProjectBuilder.builder().withName("app").build()
    val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val documents = File(createTempDirectory(), "CONTAINER-A/Documents").apply { mkdirs() }

    // The reload has already recompiled the manifest: it now carries the edit (`H2`) and is newer than
    // the install. The IDE left the pre-build snapshot (`H1`), which predates it.
    val snapshot = File(manifest.parentFile, MANIFEST_NAME + PREBUILD_MANIFEST_SUFFIX)
    snapshot.writeText(manifest.readText())
    File(snapshot.parentFile, snapshot.name + PREBUILD_STAMP_SUFFIX).writeText("1000000")
    manifest.writeText(manifest.readText().replace(""""fp": "H1"""", """"fp": "H2""""))
    assertTrue(snapshot.setLastModified(2_500_000L)) // the IDE took it after the install
    assertTrue(manifest.setLastModified(3_000_000L))

    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifest)
    task.baselineFingerprintFile.set(shard)
    val notes = mutableListOf<String>()
    task.seedBaselineFromInstalledBuild(
      documents = documents,
      udidValue = "SIM-A",
      bundleValue = "com.example.app",
      note = { notes += it },
      installedAtMillis = { _, _ -> 2_000_000L },
    )

    assertTrue("the shard was written", shard.isFile)
    val rows = EmittedClassFingerprint.parse(shard.readText())
    assertEquals(
      "THE POINT: the baseline carries the INSTALLED build's fingerprint, not this reload's edit — with " +
        "`H2` here the gate would read `current == baseline` and report a green over a stale screen",
      "H1",
      rows["app.Home()"],
    )
    assertEquals(
      "the per-simulator container record is written, exactly as a promote would",
      "CONTAINER-A\t${baselineShardDigest(shard.readText())}",
      File(shard.parentFile, "${shard.name}$BASELINE_CONTAINER_SUFFIX").readText().trim()
        .substringAfter("SIM-A\t"),
    )
    assertFalse(
      "a seed is not a delivery, so nothing may be recorded as awaiting one — an `.unconsumed` record " +
        "would demand the re-delivery of a framework nobody ever sent",
      File(shard.parentFile, "${shard.name}$BASELINE_UNCONSUMED_SUFFIX").exists(),
    )
    assertFalse("the snapshot is single-use and was consumed", snapshot.exists())
    assertFalse(
      "and so is its stamp — a stamp outliving its snapshot would describe a file that is gone",
      File(snapshot.parentFile, snapshot.name + PREBUILD_STAMP_SUFFIX).exists(),
    )
    assertTrue(
      "the seed reports itself on the diagnostic-note channel, got $notes",
      notes.any { it.startsWith(IOS_DIAGNOSTIC_NOTE_HEAD) && "seeded the instant-reload baseline" in it },
    )
  }

  @Test
  fun `the task seeds NOTHING when every candidate post-dates the install`() {
    val app = ProjectBuilder.builder().withName("app").build()
    val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H2", "covered": true}""")
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val documents = File(createTempDirectory(), "CONTAINER-A/Documents").apply { mkdirs() }
    assertTrue(manifest.setLastModified(3_000_000L))

    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifest)
    task.baselineFingerprintFile.set(shard)
    task.seedBaselineFromInstalledBuild(
      documents = documents,
      udidValue = "SIM-A",
      bundleValue = "com.example.app",
      note = {},
      installedAtMillis = { _, _ -> 2_000_000L },
    )

    assertFalse(
      "the app was installed BEFORE this manifest was written, so nothing here describes the running " +
        "image — the leg must fall back to the full reload",
      shard.exists(),
    )
  }

  /**
   * A seed writes the delta derivation's base next to the live manifest, whatever it seeded from. Deriving the
   * base's name from the seed's source would write `op-stream-manifest.json.prebuild.fullbaseline` for a seed from
   * the pre-build snapshot, which nothing reads, and every later delta would be derived against the wrong build.
   */
  @Test
  fun `a seed from the snapshot writes the delta base next to the live manifest`() {
    val app = ProjectBuilder.builder().withName("app").build()
    val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val documents = File(createTempDirectory(), "CONTAINER-A/Documents").apply { mkdirs() }
    val snapshot = File(manifest.parentFile, MANIFEST_NAME + PREBUILD_MANIFEST_SUFFIX).apply { writeText(manifest.readText()) }
    File(snapshot.parentFile, snapshot.name + PREBUILD_STAMP_SUFFIX).writeText("1000000")
    manifest.writeText(manifest.readText().replace(""""fp": "H1"""", """"fp": "H2""""))
    assertTrue(snapshot.setLastModified(2_500_000L))
    assertTrue(manifest.setLastModified(3_000_000L))
    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifest)
    task.baselineFingerprintFile.set(shard)
    task.seedBaselineFromInstalledBuild(
      documents = documents,
      udidValue = "SIM-A",
      bundleValue = "com.example.app",
      note = {},
      installedAtMillis = { _, _ -> 2_000_000L },
    )

    val base = File(manifest.parentFile, MANIFEST_NAME + FULL_BASELINE_MANIFEST_SUFFIX)
    assertTrue("the base the delta derivation reads was written", base.isFile)
    assertTrue("…with the installed build, not the edit", "\"H1\"" in base.readText() && "\"H2\"" !in base.readText())
    assertFalse(
      "and no base under the snapshot's name, which nothing reads",
      File(manifest.parentFile, MANIFEST_NAME + PREBUILD_MANIFEST_SUFFIX + FULL_BASELINE_MANIFEST_SUFFIX).exists(),
    )
  }

  /** A delta base that cannot be written is said, not swallowed: every later delta is derived against it. */
  @Test
  fun `a delta base the seed cannot write is reported where it happened`() {
    val app = ProjectBuilder.builder().withName("app").withProjectDir(createTempDirectory()).build()
    val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    assertTrue(manifest.setLastModified(1_000_000L))
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val documents = File(createTempDirectory(), "CONTAINER-A/Documents").apply { mkdirs() }
    // A non-empty directory where the base goes: the atomic rename onto it fails.
    File(manifest.parentFile, MANIFEST_NAME + FULL_BASELINE_MANIFEST_SUFFIX + "/occupied").apply {
      parentFile.mkdirs()
      writeText("x")
    }
    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifest)
    task.baselineFingerprintFile.set(shard)
    val notes = mutableListOf<String>()
    task.seedBaselineFromInstalledBuild(
      documents = documents,
      udidValue = "SIM-A",
      bundleValue = "com.example.app",
      note = { notes += it },
      installedAtMillis = { _, _ -> 2_000_000L },
    )
    assertTrue("the seed itself still lands", shard.isFile)
    assertTrue(notes.joinToString(), notes.any { "the delta base beside $MANIFEST_NAME could not be written" in it })
  }

  /**
   * A relaunch re-seeds the installed build instead of paying a full leg. The session's first seed keeps
   * the source it proved. A compile then rewrites the live manifest with the edit (`H2`), a full leg promotes that edit
   * inside launch L1, and the app is relaunched. The promoted shard now describes an image the app no longer runs,
   * and neither the live manifest nor a snapshot proves the installed build any more: the kept copy does.
   */
  @Test
  fun `after a relaunch the task re-seeds the installed build from the copy its first seed kept`() {
    withLaunchWitness {
      val app = ProjectBuilder.builder().withName("app").build()
      val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
      assertTrue(manifest.setLastModified(1_000_000L)) // the build that was installed
      val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)
      val documents = File(createTempDirectory(), "CONTAINER-A/Documents").apply { mkdirs() }
      val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
      task.manifestFile.set(manifest)
      task.baselineFingerprintFile.set(shard)
      fun seed() = task.seedBaselineFromInstalledBuild(
        documents = documents,
        udidValue = "SIM-A",
        bundleValue = "com.example.app",
        note = {},
        installedAtMillis = { _, _ -> 2_000_000L },
      )
      fun baseline() = EmittedClassFingerprint.parse(shard.readText())["app.Home()"]

      seed()
      assertEquals("the session's first save seeds the installed build", "H1", baseline())
      assertTrue("…and keeps what it proved", File(manifest.parentFile, MANIFEST_NAME + INSTALLED_BUILD_SUFFIX).isFile)

      manifest.writeText(manifest.readText().replace(""""fp": "H1"""", """"fp": "H2""""))
      assertTrue(manifest.setLastModified(3_000_000L))
      val marker = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).apply { writeText("") }
      assertTrue(marker.setLastModified(4_000_000L))
      task.promoteBaselineFingerprint(
        containerId = "CONTAINER-A",
        udidValue = "SIM-A",
        consumed = true,
        launchStamp = iosContainerLaunchStamp(documents),
      )
      assertEquals("a FULL promoted the edit in launch L1", "H2", baseline())
      seed()
      assertEquals("within L1 the shard is live, so nothing is seeded over it", "H2", baseline())

      assertTrue(marker.setLastModified(5_000_000L)) // the relaunch
      seed()
      assertEquals(
        "THE POINT: the baseline is the installed build again, so the gate pushes the edit the relaunch reverted " +
          "instead of paying a full leg for it",
        "H1",
        baseline(),
      )
      assertEquals(
        "…as a seed, which no later launch can take away",
        "-",
        File(shard.parentFile, "${shard.name}$BASELINE_LAUNCH_SUFFIX").readText().trim().substringAfterLast('\t'),
      )
    }
  }

  @Test
  fun `an Xcode simulator build keeps what it links, and a device or non-Xcode build keeps nothing`() {
    val dir = tmpDir()
    val manifest = File(dir, MANIFEST_NAME).apply { writeText("""{"k":"H1"}""") }
    val absent = File(dir, "absent-$MANIFEST_NAME")
    assertEquals("a device build's modules are not what a simulator runs", 0, captureIosXcodeBuildManifests(listOf(manifest.path), "iphoneos", 5L))
    assertEquals("…and outside Xcode there is no build to keep", 0, captureIosXcodeBuildManifests(listOf(manifest.path), null, 5L))
    assertFalse(File(dir, MANIFEST_NAME + XCODE_BUILD_SUFFIX).exists())

    assertEquals("a missing manifest is not counted as kept", 1, captureIosXcodeBuildManifests(listOf(manifest.path, absent.path), "iphonesimulator", 5L))
    val copy = File(dir, MANIFEST_NAME + XCODE_BUILD_SUFFIX)
    assertEquals("""{"k":"H1"}""", copy.readText())
    assertEquals("5", File(dir, copy.name + PREBUILD_STAMP_SUFFIX).readText().trim())
  }

  @Test
  fun `the Xcode build's capture is admitted only when that build is no newer than the install`() {
    val dir = tmpDir()
    val manifest = manifestAt(dir, 9_000_000L) // a compile since the install: candidate 1 refuses
    captureIosXcodeBuildManifest(manifest, 1_900_000L)
    val copy = File(dir, MANIFEST_NAME + XCODE_BUILD_SUFFIX)
    assertEquals("the build that was installed", copy, iosXcodeBuildCapture(manifest, 2_000_000L))
    assertEquals("…and it is the seed's answer once 1-3 have none", copy, iosBaselineSeedSource(manifest, 2_000_000L))
    assertNull("a build newer than the install was never installed", iosXcodeBuildCapture(manifest, 1_899_999L))
    assertNull("no install clock, no admission", iosXcodeBuildCapture(manifest, 0L))
    File(dir, copy.name + PREBUILD_STAMP_SUFFIX).delete()
    assertNull("an unstamped capture proves nothing", iosXcodeBuildCapture(manifest, 2_000_000L))
    assertNotNull("…and the refusal agrees", iosBaselineSeedRefusal(manifest, 2_000_000L))
  }

  @Test
  fun `with the Xcode capture switched off the same state refuses`() {
    val dir = tmpDir()
    val manifest = manifestAt(dir, 9_000_000L)
    captureIosXcodeBuildManifest(manifest, 1_900_000L)
    val prior = System.getProperty("hotswan.test.iosXcodeBuildCapture")
    try {
      System.setProperty("hotswan.test.iosXcodeBuildCapture", "false")
      assertNull(iosBaselineSeedSource(manifest, 2_000_000L))
    } finally {
      if (prior == null) System.clearProperty("hotswan.test.iosXcodeBuildCapture") else System.setProperty("hotswan.test.iosXcodeBuildCapture", prior)
    }
  }

  /**
   * The relaunch re-seed when no seed ever ran. A full leg promoted the edit inside launch L1 and nothing was
   * seeded before it, so no installed-build copy exists; the live manifest holds the edit and no snapshot is on
   * disk. Without a source, one such module would make the whole gate refuse after a relaunch. The Xcode build
   * that installed the app kept what it linked.
   */
  @Test
  fun `after a relaunch with no copy kept, the task re-seeds from what the Xcode build linked`() {
    withLaunchWitness {
      val app = ProjectBuilder.builder().withName("app").build()
      val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
      assertEquals(1, captureIosXcodeBuildManifests(listOf(manifest.path), "iphonesimulator", 1_900_000L))
      manifest.writeText(manifest.readText().replace(""""fp": "H1"""", """"fp": "H2""""))
      assertTrue(manifest.setLastModified(3_000_000L))
      val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)
      val documents = File(createTempDirectory(), "CONTAINER-A/Documents").apply { mkdirs() }
      val marker = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).apply { writeText("") }
      assertTrue(marker.setLastModified(4_000_000L))
      val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
      task.manifestFile.set(manifest)
      task.baselineFingerprintFile.set(shard)
      task.promoteBaselineFingerprint(
        containerId = "CONTAINER-A",
        udidValue = "SIM-A",
        consumed = true,
        launchStamp = iosContainerLaunchStamp(documents),
      )
      fun baseline() = EmittedClassFingerprint.parse(shard.readText())["app.Home()"]
      assertEquals("a FULL promoted the edit in launch L1", "H2", baseline())
      assertFalse("no seed ran, so nothing was kept", File(manifest.parentFile, MANIFEST_NAME + INSTALLED_BUILD_SUFFIX).exists())

      assertTrue(marker.setLastModified(5_000_000L)) // the relaunch
      val notes = mutableListOf<String>()
      task.seedBaselineFromInstalledBuild(
        documents = documents,
        udidValue = "SIM-A",
        bundleValue = "com.example.app",
        note = { notes += it },
        installedAtMillis = { _, _ -> 2_000_000L },
      )
      assertEquals("THE POINT: the installed build, from the Xcode capture: $notes", "H1", baseline())
      assertTrue(
        "…kept as this install's copy too, for the next relaunch",
        "\"H1\"" in File(manifest.parentFile, MANIFEST_NAME + INSTALLED_BUILD_SUFFIX).readText(),
      )
    }
  }

  /**
   * A snapshot on disk is kept as the installed-build copy even when no shard needs a seed. It exists only at
   * the first compile after an install, and a module whose shard is trusted today has no other way to be
   * re-seeded after a later relaunch (a dropped shard for such a module makes the whole gate refuse).
   */
  @Test
  fun `a trusted module still keeps its snapshot as the installed-build copy, paying simctl once`() {
    val app = ProjectBuilder.builder().withName("app").build()
    val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME).apply { writeText(liveShard) }
    File(shard.parentFile, "${shard.name}$BASELINE_CONTAINER_SUFFIX")
      .writeText("SIM-A\tCONTAINER-A\t${baselineShardDigest(liveShard)}\n")
    File(shard.parentFile, "${shard.name}$BASELINE_LAUNCH_SUFFIX")
      .writeText(mergeLaunchRecord(null, "SIM-A", baselineShardDigest(liveShard), launchStamp = null))
    // The first compile after the install: the snapshot holds the installed build, the live manifest the edit.
    val snapshot = File(manifest.parentFile, MANIFEST_NAME + PREBUILD_MANIFEST_SUFFIX).apply { writeText(manifest.readText()) }
    File(snapshot.parentFile, snapshot.name + PREBUILD_STAMP_SUFFIX).writeText("1000000")
    assertTrue(snapshot.setLastModified(2_500_000L))
    manifest.writeText(manifest.readText().replace(""""fp": "H1"""", """"fp": "H2""""))
    assertTrue(manifest.setLastModified(3_000_000L))
    val documents = File(createTempDirectory(), "CONTAINER-A/Documents").apply { mkdirs() }
    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifest)
    task.baselineFingerprintFile.set(shard)
    var consulted = 0
    task.seedBaselineFromInstalledBuild(
      documents = documents,
      udidValue = "SIM-A",
      bundleValue = "com.example.app",
      note = {},
      installedAtMillis = { _, _ ->
        consulted++
        2_000_000L
      },
    )

    assertEquals("once, because a snapshot was on disk", 1, consulted)
    val copy = File(manifest.parentFile, MANIFEST_NAME + INSTALLED_BUILD_SUFFIX)
    assertTrue("the installed build is kept", copy.isFile)
    assertTrue("…and it is the installed build, not the edit", "\"H1\"" in copy.readText() && "\"H2\"" !in copy.readText())
    assertEquals("…stamped with this install", "2000000", File(copy.parentFile, copy.name + PREBUILD_STAMP_SUFFIX).readText().trim())
    assertFalse("the snapshot is still dropped", snapshot.exists())
    assertEquals("and the live baseline is untouched", liveShard, shard.readText())
  }

  @Test
  fun `the task does not consult simctl when the shard is already seeded`() {
    val app = ProjectBuilder.builder().withName("app").build()
    val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME).apply { writeText(liveShard) }
    File(shard.parentFile, "${shard.name}$BASELINE_CONTAINER_SUFFIX")
      .writeText("SIM-A\tCONTAINER-A\t${baselineShardDigest(liveShard)}\n")
    // What a seed writes beside it: no launch, so a relaunch cannot take it away.
    File(shard.parentFile, "${shard.name}$BASELINE_LAUNCH_SUFFIX")
      .writeText(mergeLaunchRecord(null, "SIM-A", baselineShardDigest(liveShard), launchStamp = null))
    val documents = File(createTempDirectory(), "CONTAINER-A/Documents").apply { mkdirs() }

    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifest)
    task.baselineFingerprintFile.set(shard)
    var consulted = 0
    task.seedBaselineFromInstalledBuild(
      documents = documents,
      udidValue = "SIM-A",
      bundleValue = "com.example.app",
      note = {},
      installedAtMillis = { _, _ ->
        consulted++
        9_000_000L
      },
    )

    assertEquals("the `simctl` spawn is paid only while a shard is still empty", 0, consulted)
    assertEquals("and the live baseline is untouched", liveShard, shard.readText())
  }

  @Test
  fun `the seed note names the MODULE, not its build directory`() {
    // One parent level short, every module in a multi-module report would read as `build`. Pinned with
    // the real sidecar layout rather than by walking whatever the code happens to walk.
    assertEquals(
      "ui-components",
      generatedSidecarModuleName(
        File("/repo/app/ui-components/build/generated/hotswan-v2/$BASELINE_SHARD_FILE_NAME"),
      ),
    )
    assertTrue(
      "and the note carries it",
      "(ui-components)" in iosBaselineSeedNote(listOf("ui-components"), 1_787_313_901_885L),
    )
  }

  // ── 3b. the running process ──
  //
  // Every clock in section 1 compares two files on disk. None of them asks whether the app is executing
  // the build they agree about, and `simctl install` does not relaunch, so an app launched from build N
  // with N+1 installed underneath it would seed the gate with N+1's fingerprints, and every declaration
  // that moved between them would satisfy `baseline[key] == fp` forever after. The seed therefore needs
  // a launch witness, as `iosSessionInstallsOrNull` does before letting a reload carry less.

  @Test
  fun `a seed is refused when the app is RUNNING an older build than the one installed`() {
    assertNull("relaunched after the install — the running code IS the installed build", iosSeedLaunchRefusalOrNull(2_001L, 2_000L))
    assertNull("launched in the same millisecond — not evidence of an older process", iosSeedLaunchRefusalOrNull(2_000L, 2_000L))
    val refusal = iosSeedLaunchRefusalOrNull(1_999L, 2_000L)
    assertNotNull("a process older than the installed image may not license a seed", refusal)
    assertTrue(
      "the refusal names both clocks so the developer can see which way round it is",
      refusal!!.contains("linked at 2000") && refusal.contains("started at 1999"),
    )
    assertTrue("…and names the remedy", refusal.contains("Relaunch the app"))
  }

  @Test
  fun `NO OVER-REFUSAL — a missing launch witness abstains, it is never read as old`() {
    // An app that has never run under this runtime has neither startup file. Refusing there would disable
    // the seed permanently for that shape, which is the over-refusal direction; `0` must therefore mean
    // "cannot tell", exactly as it does everywhere else this schema uses it.
    assertNull("no witness at all", iosSeedLaunchRefusalOrNull(0L, 2_000L))
    assertNull("…and an unreadable install clock is not evidence either", iosSeedLaunchRefusalOrNull(1_000L, 0L))
  }

  @Test
  fun `the launch witness is EITHER startup file, because the two app shapes have exactly one each`() {
    val documents = File(createTempDirectory(), "CONTAINER-L/Documents").apply { mkdirs() }
    assertEquals("neither file is not a launch", 0L, iosAppLaunchStamp(documents))

    // The auto-injected-root shape: a port file and no container marker at all.
    val port = File(documents, HOTSWAN_PORT_FILE_NAME).apply { writeText("55555\n") }
    assertTrue(port.setLastModified(4_000_000L))
    assertEquals("the port file alone answers", 4_000_000L, iosAppLaunchStamp(documents))

    // The manually-wired container shape: add the marker, written later in the same startup.
    val marker = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).apply { writeText("") }
    assertTrue(marker.setLastModified(5_000_000L))
    assertEquals("the LATER of the two, so one stale file cannot drag the answer backwards", 5_000_000L, iosAppLaunchStamp(documents))

    assertTrue(marker.setLastModified(3_000_000L))
    assertEquals("…in either order", 4_000_000L, iosAppLaunchStamp(documents))
  }

  @Test
  fun `END TO END — the task does not seed a shard for a build the running app never loaded`() {
    val app = ProjectBuilder.builder().withName("app").build()
    // A manifest that predates the install, i.e. section 1's happiest admission: on disk everything says
    // "seed me". The only thing wrong is that the app is still running the build from before.
    val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    assertTrue(manifest.setLastModified(1_000_000L))
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val documents = File(createTempDirectory(), "CONTAINER-S/Documents").apply { mkdirs() }
    val marker = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).apply { writeText("") }
    assertTrue("the process started BEFORE the installed image was linked", marker.setLastModified(1_500_000L))

    val task = app.tasks.register("hotswanReloadProbeStale", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifest)
    task.baselineFingerprintFile.set(shard)
    val notes = mutableListOf<String>()
    task.seedBaselineFromInstalledBuild(
      documents = documents,
      udidValue = "SIM-S",
      bundleValue = "com.example.app",
      note = { notes += it },
      installedAtMillis = { _, _ -> 2_000_000L },
    )

    assertFalse(
      "THE POINT: the shard stays empty, so the gate keeps flagging these declarations and the full leg " +
        "still applies them — a seed here would have made `baseline[key] == fp` true forever",
      shard.isFile,
    )
    assertTrue(
      "…and the developer is told why, under the head the IDE streams but never reads as a failure: $notes",
      notes.any { it.startsWith(IOS_DIAGNOSTIC_NOTE_HEAD) && it.contains("newer build installed") },
    )
  }

  @Test
  fun `NO OVER-REFUSAL, END TO END — the same shard IS seeded once the app has been relaunched`() {
    val app = ProjectBuilder.builder().withName("app").build()
    val manifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    assertTrue(manifest.setLastModified(1_000_000L))
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val documents = File(createTempDirectory(), "CONTAINER-F/Documents").apply { mkdirs() }
    val marker = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).apply { writeText("") }
    assertTrue("the app came back up AFTER the install", marker.setLastModified(2_500_000L))

    val task = app.tasks.register("hotswanReloadProbeFresh", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifest)
    task.baselineFingerprintFile.set(shard)
    val notes = mutableListOf<String>()
    task.seedBaselineFromInstalledBuild(
      documents = documents,
      udidValue = "SIM-F",
      bundleValue = "com.example.app",
      note = { notes += it },
      installedAtMillis = { _, _ -> 2_000_000L },
    )

    assertTrue("the ordinary session must still get its first save fast", shard.isFile)
    assertEquals("H1", EmittedClassFingerprint.parse(shard.readText())["app.Home()"])
  }

  // ── 4. the cross-build literal the IDE has to spell the same way ──

  @Test
  fun `the pre-build snapshot suffix is a frozen wire contract`() {
    // The IDE (`:plugin`, a separate Gradle build) writes `op-stream-manifest.json.prebuild` by literal.
    // Renaming this without renaming it there makes the seed silently unreachable, and the failure mode
    // is "the first save is slow again", which no test would otherwise notice.
    assertEquals(".prebuild", PREBUILD_MANIFEST_SUFFIX)
    assertEquals(".stamp", PREBUILD_STAMP_SUFFIX)
    assertEquals("op-stream-manifest.json.prebuild", MANIFEST_NAME + PREBUILD_MANIFEST_SUFFIX)
    assertEquals(
      "op-stream-manifest.json.prebuild.stamp",
      MANIFEST_NAME + PREBUILD_MANIFEST_SUFFIX + PREBUILD_STAMP_SUFFIX,
    )
  }

  // ── helpers ──

  private fun createTempDirectory(): File =
    java.nio.file.Files.createTempDirectory("hotswan-seed").toFile().also { it.deleteOnExit() }

  /** The launch witness ships off (see `baselineLaunchWitnessed`); these tests are its on arm. */
  private fun withLaunchWitness(block: () -> Unit) {
    val prior = System.getProperty("hotswan.test.iosBaselineLaunchWitness")
    try {
      System.setProperty("hotswan.test.iosBaselineLaunchWitness", "true")
      block()
    } finally {
      if (prior == null) {
        System.clearProperty("hotswan.test.iosBaselineLaunchWitness")
      } else {
        System.setProperty("hotswan.test.iosBaselineLaunchWitness", prior)
      }
    }
  }

  /** Create (and return) `<project>/build/generated/hotswan-v2/op-stream-manifest.json` with [decls]. */
  private fun manifestFileIn(project: Project, decls: String): File {
    val file = project.layout.buildDirectory
      .file("generated/hotswan-v2/$MANIFEST_NAME").get().asFile
    file.parentFile.mkdirs()
    val stamp = ManifestStampTestSupport.stampJson(
      listOf(ManifestStampTestSupport.sourceFile(File(project.projectDir, "src"))),
      module = project.name,
    )
    file.writeText(
      """{"schemaVersion": 3, "count": 1, "build": $stamp, """ +
        """"composables": [], "reloadableDecls": [$decls]}""",
    )
    return file
  }

  private companion object {
    const val MANIFEST_NAME: String = "op-stream-manifest.json"
  }
}
