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
import java.io.FileInputStream
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Fail-closed dependency-manifest resolution and atomic, locked baseline sidecars on the iOS leg. Both
 * guard against a failure that is silent and lands in the direction of a false green.
 *
 * Dependency manifests: [HotReloadIosTask.dependencyManifestResolution] resolves the cross-module manifest
 * set from three sources. A dropped module's declarations are in neither the gate's `current` set nor its
 * baseline, so an edit there would pass the gate vacuously. Resolution failures are therefore recorded,
 * reported on the `quiet` channel, and turned by [IosDependencyManifests.refusalOrNull] into a
 * [OpStreamPushResult.NotApplicable], so the warm restart (which relinks every module) applies the edit.
 *
 * Baseline sidecars: `<shard>.container` and `<shard>`[BASELINE_UNCONSUMED_SUFFIX] are read-modify-write
 * merges. A truncating write lets a concurrent reader see an empty `.unconsumed`, which parses as "no
 * delivery pending" and re-enables a zero-update `Applied(0)` success over a payload nothing loaded. Both
 * sidecars go through [atomicWriteText] under [withBaselineShardLock], and write failures are reported.
 */
class HotReloadIosFailClosedPromoteTest {

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // dependency-manifest resolution is logged and fails closed
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * A dependency-manifest source that throws must be recorded and reported, so the caller knows a module
   * was dropped instead of proceeding onto the fast path with fewer modules.
   */
  @Test fun `a throwing dependency-manifest source is recorded and reported, not silently dropped`() {
    val project = ProjectBuilder.builder().build()
    val task = project.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifestIn(project))
    // A file-collection element that throws when the collection is resolved: the execution-time shape of
    // a `dependencyManifestFiles` provider whose upstream failed.
    task.dependencyManifestFiles.from(Callable<File> { error("dependency walk exploded") })

    val notes = mutableListOf<String>()
    val resolution = task.dependencyManifestResolution(note = notes::add)

    assertEquals(
      "the failure must be RECORDED — this is what turns a silent narrowing of the module set into a " +
        "verdict the caller can act on; got ${resolution.failures}",
      1,
      resolution.failures.size,
    )
    assertTrue(
      "the recorded failure must name WHICH resolution failed and the exception, got ${resolution.failures}",
      resolution.failures.single().contains("dependency walk") &&
        resolution.failures.single().contains("IllegalStateException"),
    )
    assertEquals("exactly one note, one per failure, got $notes", 1, notes.size)
    assertTrue(
      "the note must ride the `hotswan-ios: note — ` head: the IDE streams that family and " +
        "`resolveIosGradleFailureReason` excludes it from failure picking (this build still succeeds via " +
        "the full reload). Got: ${notes.single()}",
      notes.single().startsWith(IOS_DIAGNOSTIC_NOTE_HEAD),
    )
    assertTrue(
      "the note must state the CONSEQUENCE, not just the mechanism — `a module was dropped` is " +
        "unactionable, `an edit to it would have looked applied and wasn't` is the fact. Got: ${notes.single()}",
      notes.single().contains("stay stale on screen"),
    )
  }

  /** ...and the recorded failure must refuse the fast path, so resolution fails closed. */
  @Test fun `a resolution failure refuses the instant path on both task shapes`() {
    val refusal = IosDependencyManifests(files = emptyList(), failures = listOf("walk: IOException"))
      .refusalOrNull()

    assertNotNull("a failed resolution must produce a refusal, not a silent pass", refusal)
    assertTrue(
      "NotApplicable, never Failed — nothing was pushed and no device refused anything",
      refusal is OpStreamPushResult.NotApplicable,
    )
    assertTrue(
      "the reason must name the mechanism so the log line is self-explaining, got ${refusal!!.reason}",
      refusal.reason.startsWith("could not resolve the dependency modules' instant-reload data"),
    )
    assertTrue("the reason carries the detail, got ${refusal.reason}", refusal.reason.contains("IOException"))
    // The routing the refusal buys: the full task falls through to the warm-restart copy (which relinks
    // every module, so the unseen module's edit lands), and the link-free fast task signals the fall-back
    // the IDE keys phase 2 on. Neither can report a success.
    assertEquals(FastDecision.COPY, fastPathDecision(refusal, fastPathOnly = false))
    assertEquals(FastDecision.FALLBACK, fastPathDecision(refusal, fastPathOnly = true))
  }

  /** An ordinary build records no failure, so the push proceeds unchanged. */
  @Test fun `a clean resolution forces no verdict at all`() {
    val project = ProjectBuilder.builder().build()
    val dependency = ProjectBuilder.builder().withName("ui").withParent(project).build()
    val task = project.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifestIn(project))
    val dependencyManifest = manifestIn(dependency)
    task.dependencyManifestFiles.from(dependencyManifest)

    val notes = mutableListOf<String>()
    val resolution = task.dependencyManifestResolution(note = notes::add)

    assertEquals(emptyList<String>(), resolution.failures)
    assertEquals(listOf(dependencyManifest), resolution.files)
    assertEquals("a clean build must stay silent", emptyList<String>(), notes)
    assertNull("no failure ⇒ no verdict ⇒ the push proceeds byte-for-byte as before", resolution.refusalOrNull())
    // The promote path's entry point returns the same files.
    assertEquals(listOf(dependencyManifest), task.resolvedDependencyManifests())
  }

  /**
   * An absent value is not a failure. An unset `manifestFile` or an unwired resolved graph is the ordinary
   * single-module shape and must not refuse anything, or every such consumer would always warm-restart.
   */
  @Test fun `absent inputs are not failures`() {
    val project = ProjectBuilder.builder().build()
    val task = project.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()

    val notes = mutableListOf<String>()
    val resolution = task.dependencyManifestResolution(note = notes::add)

    assertEquals(emptyList<String>(), resolution.failures)
    assertEquals(emptyList<File>(), resolution.files)
    assertEquals(emptyList<String>(), notes)
    assertNull(resolution.refusalOrNull())
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // the baseline sidecars are written atomically, under a lock, and never swallow a failure
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * A reader that already has the sidecar open must see either the old bytes or the new ones, never a
   * truncated file. `File.writeText` truncates in place, and an empty `.unconsumed` would mean "no delivery
   * pending". Drives the real promote on a real task, so it pins the wiring and not just the helper.
   */
  @Test fun `a reader holding the unconsumed sidecar open never sees a torn write`() {
    val (task, shard) = promoteHarness()
    val retryRecord = File(shard.parentFile, "${shard.name}$BASELINE_UNCONSUMED_SUFFIX")
    retryRecord.writeText("SIM-OLD\n")

    FileInputStream(retryRecord).use { open ->
      task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-NEW", consumed = false)
      assertEquals(
        "the already-open reader must still see the PRE-promote bytes — a rename swaps the directory " +
          "entry, a truncating writeText mutates the very file this handle points at",
        "SIM-OLD\n",
        open.readBytes().toString(Charsets.UTF_8),
      )
    }
    assertTrue(
      "…and the merged record is on disk afterwards",
      deliveryUnconsumedForSim(retryRecord.readText(), "SIM-OLD") &&
        deliveryUnconsumedForSim(retryRecord.readText(), "SIM-NEW"),
    )
  }

  /** The same property for the `.container` sidecar, written by the same read-modify-write. */
  @Test fun `a reader holding the container sidecar open never sees a torn write`() {
    val (task, shard) = promoteHarness()
    val sidecar = File(shard.parentFile, "${shard.name}$BASELINE_CONTAINER_SUFFIX")
    sidecar.writeText(mergeContainerRecord(null, "SIM-OLD", "CONTAINER-OLD", baselineShardDigest("OLD-SHARD")))
    val before = sidecar.readText()

    FileInputStream(sidecar).use { open ->
      task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-NEW", consumed = true)
      assertEquals(before, open.readBytes().toString(Charsets.UTF_8))
    }
    // The other simulator's record must come through the merge verbatim, digest included. Asserted on the
    // line rather than through `baselineTrustedForContainer`, because SIM-OLD is deliberately recorded
    // against different shard content here and must therefore not trust the one this promote published.
    assertTrue(
      "the other simulator's record survives the merge: ${sidecar.readText()}",
      sidecar.readText().lineSequence().any {
        it == "SIM-OLD\tCONTAINER-OLD\t${baselineShardDigest("OLD-SHARD")}"
      },
    )
  }

  /** The helper itself, isolated: same guarantee, plus no temp litter left behind. */
  @Test fun `atomicWriteText replaces the file wholesale and leaves no temp sibling`() {
    val dir = createTempDir("hotswan-atomic")
    val target = File(dir, "sidecar.txt").apply { writeText("OLD") }

    FileInputStream(target).use { open ->
      atomicWriteText(target, "NEW-AND-LONGER")
      assertEquals("OLD", open.readBytes().toString(Charsets.UTF_8))
    }
    assertEquals("NEW-AND-LONGER", target.readText())
    assertEquals(
      "the temp file must not survive — a litter of `.tmp-…` siblings next to the baseline is a " +
        "permanent puzzle for anyone reading the generated dir. Left: ${dir.list()?.toList()}",
      listOf("sidecar.txt"),
      dir.list()?.sorted(),
    )
  }

  /**
   * A promote whose write cannot succeed must leave a note rather than be swallowed. The failure is forced
   * by pointing the shard under a path whose parent is a regular file, so the directory cannot be created.
   */
  @Test fun `a promotion that cannot write reports instead of swallowing`() {
    val project = ProjectBuilder.builder().build()
    val task = project.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifestIn(project))
    val blocker = File(createTempDir("hotswan-blocked"), "not-a-directory").apply { writeText("x") }
    task.baselineFingerprintFile.set(File(blocker, "hotswan-v2/$BASELINE_SHARD_FILE_NAME"))

    val notes = mutableListOf<String>()
    task.promoteBaselineFingerprint("CONTAINER-A", "SIM-A", consumed = false, note = notes::add)

    assertTrue(
      "a promotion failure must be reported — a silently-missing `.unconsumed` record hands the next " +
        "no-change reload a green `Applied(0)` over a payload nothing loaded. Got: $notes",
      notes.any {
        it.startsWith(IOS_DIAGNOSTIC_NOTE_HEAD) &&
          it.contains("could not record this delivery in the instant-reload baseline")
      },
    )
    assertTrue(
      "the note must say the delivery itself is fine, or it reads as a failed build",
      notes.single().contains("The framework WAS delivered"),
    )
  }

  /** The note is honest about both costs, and names the file it could not write. */
  @Test fun `the promotion-failure note names the shard and both consequences`() {
    val note = baselinePromotionFailureNote(File("/x/op-stream-baseline.json"), java.io.IOException("no space"))
    assertTrue(note.contains("/x/op-stream-baseline.json"))
    assertTrue(note.contains("IOException: no space"))
    assertTrue("cost 1 — the next reload cannot fast-path", note.contains("full reload rather than an instant one"))
    assertTrue("cost 2 — the retry is lost", note.contains("will not be retried automatically"))
    // The outer, per-delivery wrapper has no single shard to name.
    assertFalse(baselinePromotionFailureNote(null, java.io.IOException("x")).contains("("))
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // Mutual exclusion. One shard can have concurrent writers (a delivery promotes every dependency
  // module's shard while that module's own reload task promotes the same file), and both sidecars are
  // read-modify-write merges, so an interleaving drops the loser's per-simulator record.
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  @Test fun `withBaselineShardLock blocks a second writer while the first holds it`() {
    val shard = File(createTempDir("hotswan-lock"), BASELINE_SHARD_FILE_NAME)
    val firstInside = CountDownLatch(1)
    val releaseFirst = CountDownLatch(1)
    val secondEntered = CountDownLatch(1)

    val holder = Thread {
      withBaselineShardLock(shard, note = {}) {
        firstInside.countDown()
        releaseFirst.await(10, TimeUnit.SECONDS)
      }
    }
    val contender = Thread { withBaselineShardLock(shard, note = {}) { secondEntered.countDown() } }

    holder.start()
    assertTrue("the first writer must get in", firstInside.await(10, TimeUnit.SECONDS))
    contender.start()
    assertFalse(
      "the second writer must NOT be inside while the first holds the shard — without exclusion both " +
        "read the same stale sidecar and the loser's per-simulator record is lost",
      secondEntered.await(300, TimeUnit.MILLISECONDS),
    )
    releaseFirst.countDown()
    assertTrue("…and it must get in once the first leaves", secondEntered.await(10, TimeUnit.SECONDS))
    holder.join(10_000)
    contender.join(10_000)
  }

  /**
   * The lock must leave no trace in the generated dir, which `IosResolvedGraphModuleSetTest` checks
   * byte-for-byte after a consumed delivery. That is why the lock lives in the JVM temp dir, keyed by the
   * shard's absolute path, rather than as a `.lock` sibling.
   */
  @Test fun `the shard lock lives outside the generated dir and is stable per shard path`() {
    val shard = File(createTempDir("hotswan-lockplace"), BASELINE_SHARD_FILE_NAME)
    val lock = baselineShardLockFile(shard)

    assertFalse(
      "the lock must not be a sibling of the shard — the generated dir is gated byte-for-byte",
      lock.parentFile == shard.parentFile,
    )
    assertEquals(
      "…and it must be the SAME file for the same shard across processes, or the cross-daemon half of " +
        "the exclusion does nothing",
      lock,
      baselineShardLockFile(File(shard.absolutePath)),
    )
    assertFalse(
      "a different shard must not share a lock (over-serialising two modules' promotes)",
      lock == baselineShardLockFile(File(shard.parentFile, "other-$BASELINE_SHARD_FILE_NAME")),
    )
    withBaselineShardLock(shard, note = {}) { atomicWriteText(shard, "x") }
    assertEquals(
      "nothing but the shard itself may appear next to it, got ${shard.parentFile.list()?.toList()}",
      listOf(BASELINE_SHARD_FILE_NAME),
      shard.parentFile.list()?.sorted(),
    )
  }

  /**
   * The property the lock buys, under real contention: every simulator that recorded an unconsumed
   * delivery is still recorded at the end. Unlocked, the read-merge-write interleaves and records vanish.
   */
  @Test fun `concurrent unconsumed merges never lose a simulator's record`() {
    val shard = File(createTempDir("hotswan-merge"), BASELINE_SHARD_FILE_NAME)
    val retryRecord = File(shard.parentFile, "${shard.name}$BASELINE_UNCONSUMED_SUFFIX")
    val sims = (1..4).map { "SIM-$it" }
    val start = CountDownLatch(1)

    val threads = sims.map { sim ->
      Thread {
        start.await(10, TimeUnit.SECONDS)
        repeat(40) {
          // The promote's read-modify-write, through the promote's own primitives.
          withBaselineShardLock(shard, note = {}) {
            val existing = retryRecord.takeIf { it.isFile }?.readText()
            atomicWriteText(retryRecord, mergeUnconsumedRecord(existing, sim))
          }
        }
      }
    }
    threads.forEach { it.start() }
    start.countDown()
    threads.forEach { it.join(30_000) }

    val body = retryRecord.readText()
    for (sim in sims) {
      assertTrue("$sim's pending delivery must still be recorded, got `$body`", deliveryUnconsumedForSim(body, sim))
    }
  }

  // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

  /** A task with a readable own manifest and a writable shard next to it. Returns (task, shard). */
  private fun promoteHarness(): Pair<HotReloadIosTask, File> {
    val project = ProjectBuilder.builder().build()
    val task = project.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    val manifest = manifestIn(project)
    task.manifestFile.set(manifest)
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)
    task.baselineFingerprintFile.set(shard)
    return task to shard
  }

  /** `<project>/build/generated/hotswan-v2/op-stream-manifest.json` with one covered declaration. */
  private fun manifestIn(project: Project): File {
    val file = project.layout.buildDirectory
      .file("generated/hotswan-v2/op-stream-manifest.json").get().asFile
    file.parentFile.mkdirs()
    file.writeText(
      """{"schemaVersion": 3, "count": 0, "composables": [], """ +
        """"reloadableDecls": [{"key": "${project.name}.Home()", "fp": "H1", "covered": true}]}""",
    )
    return file
  }

  private fun createTempDir(prefix: String): File =
    java.nio.file.Files.createTempDirectory(prefix).toFile().also { it.deleteOnExit() }
}
