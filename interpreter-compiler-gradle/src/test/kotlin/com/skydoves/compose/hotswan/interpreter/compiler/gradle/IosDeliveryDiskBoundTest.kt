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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/**
 * A reload session must cost O(1) disk, not O(reloads), on the host side too.
 *
 * The runtime bounds the simulator's `Documents/` when a reload container is hosting: it reclaims each
 * payload on every arm of its poll. But the container is a manual Swift line while
 * `HotSwanReloadableRoot` is auto-injected, so a plugin-only consumer reaches the delivery with nothing
 * that will consume the payload and nothing that will reclaim it. `<baseName>.framework` is a
 * never-repeating name, so the `destination.deleteRecursively()` the copy begins with never removes an
 * earlier bundle; without reclaiming, every delivery stays for the life of the app session.
 *
 * The reclaim mirrors what the delta leg does for `*.hotswandelta`, and the tests below constrain it by
 * what it must never touch: `hotswan_state.bin`, the port file, the container presence marker and the
 * delivery verdict all live in the same directory, and a bug that let one of them through would not look
 * like a bug, it would look like state loss.
 */
class IosDeliveryDiskBoundTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  /** One delivered bundle plus the provenance sidecar the runtime writes beside it. */
  private fun delivery(documents: File, base: String, withSidecar: Boolean = true): File {
    val bundle = File(documents, "$base.framework")
    File(bundle, "Headers").mkdirs()
    File(bundle, base).writeText("mach-o")
    if (withSidecar) File(documents, "$base.framework$IOS_DELIVERY_BASE_SIDECAR_SUFFIX").writeText("stamp")
    return bundle
  }

  /** Everything in `Documents/` that is not a delivery, and that losing would read as state loss. */
  private fun protectedFiles(documents: File): List<File> = listOf(
    File(documents, "hotswan_state.bin"),
    File(documents, "hotswan_v2_port"),
    File(documents, HOTSWAN_CONTAINER_MARKER_NAME),
    File(documents, HOTSWAN_CONTAINER_ACK_NAME),
    File(documents, "some-user-file.framework.txt"),
  ).onEach { it.writeText("keep") }

  // ── the pure selection ──────────────────────────────────────────────────────────────────────────

  @Test
  fun `only a delivered framework is reclaimable, and this matches the runtime's own rule`() {
    assertTrue(iosIsReclaimableDelivery("hotswanreload1.framework"))
    assertFalse("an in-flight staging bundle may belong to a CONCURRENT host", iosIsReclaimableDelivery(".stg_x.framework"))
    assertFalse(iosIsReclaimableDelivery(".framework"))
    assertFalse(iosIsReclaimableDelivery("hotswan_state.bin"))
    assertFalse(iosIsReclaimableDelivery("x.framework.txt"))
    assertFalse(iosIsReclaimableDelivery("x$IOS_DELTA_FILE_SUFFIX"))
    // A frozen wire contract with `HotSwanDeliveryProvenance.HOTSWAN_DELIVERY_BASE_SUFFIX`.
    assertEquals(".hotswan-base", IOS_DELIVERY_BASE_SIDECAR_SUFFIX)
  }

  @Test
  fun `the delivery being published is kept, everything it supersedes is not`() {
    val names = listOf(
      "old1.framework",
      "old2.framework",
      "new.framework",
      ".stg_new.framework",
      "hotswan_state.bin",
      HOTSWAN_CONTAINER_MARKER_NAME,
    )
    assertEquals(
      listOf("old1.framework", "old2.framework"),
      iosSupersededDeliveries(names, keep = setOf("new.framework", ".stg_new.framework")),
    )
  }

  // ── the deleting half, against a real directory ─────────────────────────────────────────────────

  @Test
  fun `a delivery reclaims its predecessors and their sidecars, and nothing else`() {
    val documents = tmp.newFolder("Documents")
    delivery(documents, "hotswanreload1")
    delivery(documents, "hotswanreload2", withSidecar = false)
    val current = delivery(documents, "hotswanreload3")
    val staging = File(documents, ".stg_hotswanreload3.framework").apply { mkdirs() }
    val kept = protectedFiles(documents)

    val reclaimed = reclaimPriorIosDeliveries(
      documents,
      keep = setOf(current.name, staging.name),
    )

    assertEquals(2, reclaimed)
    assertFalse(File(documents, "hotswanreload1.framework").exists())
    assertFalse(
      "a sidecar must never outlive the payload it describes",
      File(documents, "hotswanreload1.framework$IOS_DELIVERY_BASE_SIDECAR_SUFFIX").exists(),
    )
    assertFalse(File(documents, "hotswanreload2.framework").exists())
    assertTrue("the delivery being published now", current.isDirectory)
    assertTrue("another host's in-flight staging bundle", staging.isDirectory)
    kept.forEach { assertTrue("${it.name} must survive a sweep", it.isFile) }
  }

  @Test
  fun `N reloads leave exactly one delivery behind`() {
    val documents = tmp.newFolder("Documents")
    repeat(8) { i ->
      val name = "hotswanreload$i.framework"
      reclaimPriorIosDeliveries(documents, keep = setOf(name, ".stg_$name"))
      delivery(documents, "hotswanreload$i")
    }
    assertEquals(
      listOf("hotswanreload7.framework"),
      documents.list().orEmpty().filter { iosIsReclaimableDelivery(it) },
    )
  }

  @Test
  fun `an absent or unreadable Documents directory is not an error`() {
    assertEquals(0, reclaimPriorIosDeliveries(File(tmp.root, "never-created"), keep = emptySet()))
  }

  // ── the packaging stamps ────────────────────────────────────────────────────────────────────────

  /**
   * One stamp is written per distinct `.app` path, so a machine whose DerivedData is regenerated mints a
   * new one each time. The prune rule is exact rather than an age window: a stamp none of whose recorded
   * files still exists describes a bundle that is gone, so `IosDeliveredArtifacts.driftReason` can only
   * ever answer "do the work" for it.
   */
  @Test
  fun `a stamp whose bundle is gone is dropped, one that still has a file is kept`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanPackageProbe", HotSwanIosDynamicCachePackageTask::class.java).get()
    val dir = tmp.newFolder("stamps")

    val living = File(dir, "living.dylib").apply { writeText("mach-o") }
    val stampFor: (String, List<File>) -> File = { name, delivered ->
      File(dir, HotSwanIosDynamicCachePackageTask.STAMP_PREFIX + name + HotSwanIosDynamicCachePackageTask.STAMP_SUFFIX)
        .also {
          IosDeliveredArtifacts.write(
            it,
            IosDeliveredArtifacts.Stamp("fp", IosDeliveredArtifacts.identitiesOf(delivered)),
          )
        }
    }
    val current = stampFor("current", listOf(living))
    val alive = stampFor("alive", listOf(living))
    val dead = stampFor("dead", listOf(File(dir, "gone.dylib").apply { writeText("x") }))
    File(dir, "gone.dylib").delete()
    val unreadable = File(dir, "delivered-garbage.stamp").apply { writeText("not a stamp") }
    val unrelated = File(dir, "notes.txt").apply { writeText("keep me") }

    task.pruneDeadDeliveryStamps(current)

    assertTrue("the stamp just written", current.isFile)
    assertTrue("another bundle the developer still builds into", alive.isFile)
    assertFalse("a stamp for a bundle that no longer exists", dead.exists())
    assertFalse("a stamp no reader can parse is already `no delivery recorded`", unreadable.exists())
    assertTrue("anything that is not a delivery stamp", unrelated.isFile)
  }

  // ── the baseline promote's unsynchronised degrade ───────────────────────────────────────────────

  /**
   * `withBaselineShardLock` runs the promote unsynchronised when the lock cannot be taken, which is the
   * right call: refusing to promote would cost the socket fast path its only seeding point. It must say
   * so on either arm, because the consequence of the missing lock is invisible: an interleaved merge
   * drops a pending `.unconsumed` record, which re-enables the `Applied(0)` green over a payload nothing
   * ever loaded.
   */
  @Test
  fun `a promote that could not create its lock file still runs, and says so`() {
    val notes = mutableListOf<String>()
    val shard = File(tmp.newFolder("shard"), "iosSimulatorArm64.baseline")

    val result = withBaselineShardLock(
      shard,
      lockFile = File(tmp.root, "no-such-directory/shard.lock"),
      note = { notes += it },
    ) { "promoted" }

    assertEquals("promoted", result)
    assertEquals(1, notes.size)
    assertTrue(notes.single().contains("WITHOUT the cross-process lock"))
    assertTrue("the shard has to be identifiable", notes.single().contains(shard.name))
  }

  @Test
  fun `a promote that could not LOCK an existing lock file still runs, and says so`() {
    val notes = mutableListOf<String>()
    val lockFile = File(tmp.newFolder("locks"), "shared.lock")
    // A lock this JVM already holds on another channel: `FileChannel.lock` answers
    // `OverlappingFileLockException`, which is the second degrade arm.
    RandomAccessFile(lockFile, "rw").use { held ->
      held.channel.lock().use {
        val result = withBaselineShardLock(
          File(tmp.newFolder("shard2"), "iosSimulatorArm64.baseline"),
          lockFile = lockFile,
          note = { notes += it },
        ) { "promoted" }
        assertEquals("promoted", result)
      }
    }
    assertEquals(1, notes.size)
    assertTrue(notes.single().contains("WITHOUT the cross-process lock"))
  }

  /**
   * The prune, driven through the real `packageBundle()` rather than by calling it: a developer's
   * DerivedData directory is regenerated (a rename, a Clean Build Folder, a CI job with its own
   * `-derivedDataPath`) and the stamp for the bundle that is gone must go with it, while the stamp for
   * the bundle they still build into must not.
   */
  @Test
  fun `packaging into a second bundle drops the stamp of one that no longer exists`() {
    val cacheRoot = tmp.newFolder("dyncache")
    val layout = IosDynamicCacheLayout(cacheRoot)
    realCacheDylib(layout, layout.deps, "stdlib")
    realCacheDylib(layout, layout.app, "app:shared")
    val framework = realFramework()
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanPackagePruneProbe", HotSwanIosDynamicCachePackageTask::class.java).get()
    task.cacheRoot.set(cacheRoot)
    task.frameworkDirectory.set(framework)
    IosDeliveredArtifacts.write(
      iosDeliveredFrameworkStamp(cacheRoot),
      IosDeliveredArtifacts.Stamp(
        inputs = "irrelevant",
        delivered = IosDeliveredArtifacts.identitiesOf(listOf(File(framework, "shared"))),
      ),
    )

    val first = File(tmp.newFolder("derived-1"), "Example.app")
    val second = File(tmp.newFolder("derived-2"), "Example.app")
    val stampOf: (File) -> File = { bundle ->
      File(
        task.temporaryDir,
        HotSwanIosDynamicCachePackageTask.STAMP_PREFIX +
          IosDeliveredArtifacts.fingerprint(listOf(bundle.path)) +
          HotSwanIosDynamicCachePackageTask.STAMP_SUFFIX,
      )
    }
    val packageInto: (File) -> Unit = { bundle ->
      task.buildEnvironment.set(
        mapOf(
          "WRAPPER_NAME" to bundle.name,
          "BUILT_PRODUCTS_DIR" to bundle.parentFile.path,
          "PLATFORM_NAME" to "iphonesimulator",
          "CONFIGURATION" to "Debug",
        ),
      )
      task.packageBundle()
    }

    packageInto(first)
    assertTrue(stampOf(first).isFile)

    // The DerivedData directory the developer had is gone; the one they now build into is not.
    first.parentFile.deleteRecursively()
    packageInto(second)

    assertTrue("the bundle just packaged", stampOf(second).isFile)
    assertFalse("the stamp of a bundle that no longer exists", stampOf(first).exists())
  }

  /**
   * The one edge no unit test in this module can execute: the reclaim is called from inside
   * `deliverToSimulator`'s copy stage, which needs a booted simulator and a linked framework. Pinned at
   * the source, the way the sibling wiring tests pin `nonDynamicFrameworkRefusal`'s position: what
   * matters is not only that the reclaim exists but that it runs before the new payload lands.
   */
  @Test
  fun `the copy stage sweeps before it publishes`() {
    val body = taskSource("HotReloadIosTask.kt")
    val sweepAt = body.indexOf("reclaimPriorIosDeliveries(documents, keep = setOf(staging.name, destination.name))")
    val copyAt = body.indexOf("sourceFramework.copyRecursively(staging, overwrite = true)")
    assertTrue("the sweep must be wired into the delivery, not merely exist", sweepAt > 0)
    assertTrue("…and it must run before the new payload lands", copyAt > sweepAt)
  }

  private fun realDylib(): File = requireNotNull(
    File(System.getProperty("java.home"), "lib").listFiles()
      ?.firstOrNull { it.isFile && it.name.endsWith(".dylib") },
  ) { "no Mach-O dylib under ${System.getProperty("java.home")}/lib to build a fixture from" }

  private fun realCacheDylib(layout: IosDynamicCacheLayout, root: File, unique: String): File {
    val bin = File(File(root, layout.cacheDirectoryName(unique, perFile = false)), "bin")
    bin.mkdirs()
    return File(bin, "lib$unique-cache.dylib").apply { realDylib().copyTo(this, overwrite = true) }
  }

  private fun realFramework(): File {
    val framework = tmp.newFolder("shared.framework")
    realDylib().copyTo(File(framework, "shared"), overwrite = true)
    File(framework, "Info.plist").writeText(
      "<?xml version=\"1.0\"?><plist version=\"1.0\"><dict>" +
        "<key>CFBundleExecutable</key><string>shared</string>" +
        "<key>CFBundleIdentifier</key><string>dev.hotswan.test.shared</string></dict></plist>",
    )
    return framework
  }

  /** The named task source, comments stripped, as the sibling wiring tests read it. */
  private fun taskSource(fileName: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null && !File(dir, "interpreter-compiler-gradle").isDirectory) dir = dir.parentFile
    val root = requireNotNull(dir) { "could not find the repository root from ${System.getProperty("user.dir")}" }
    val file = File(
      root,
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/" +
        "compiler/gradle/$fileName",
    )
    assertTrue("${file.path} must exist", file.isFile)
    return file.readLines()
      .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
      .joinToString("\n")
  }

  @Test
  fun `the unsynchronised note explains the symptom it would produce, and reassures about the build`() {
    val note = unsynchronisedBaselinePromoteNote(File("/x/app.baseline"), "FileNotFoundException: read-only")
    assertTrue(note.contains("app.baseline"))
    assertTrue(note.contains("read-only"))
    assertTrue("the reader must be able to connect it to what they will SEE", note.contains("0 update(s)"))
    assertTrue(note.contains("Your app and this reload are unaffected"))
  }
}
