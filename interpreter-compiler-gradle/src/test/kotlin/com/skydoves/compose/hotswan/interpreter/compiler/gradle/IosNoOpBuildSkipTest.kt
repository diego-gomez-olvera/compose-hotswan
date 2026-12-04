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

import org.gradle.api.internal.TaskOutputsInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A build in which nothing changed must cost nothing, and must never mistake a missing or foreign
 * artifact for one it delivered.
 *
 * The two tasks these cover produce something Gradle cannot track, so without a recorded delivery they
 * would re-run on every build. Every test here constrains the skip by consequence (what is on disk
 * afterwards), because the direction that matters is "did it stay correct when the artifact was
 * tampered with", not "did it get faster".
 */
class IosNoOpBuildSkipTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  // ── the recorded delivery, on its own ────────────────────────────────────────────────────────────

  @Test
  fun `a delivery round-trips, and anything else reads as no delivery at all`() {
    val file = File(tmp.newFolder(), "a.dylib")
    file.writeBytes(ByteArray(32))
    val stamp = IosDeliveredArtifacts.Stamp(
      inputs = "fingerprint",
      delivered = IosDeliveredArtifacts.identitiesOf(listOf(file)),
    )
    assertEquals(stamp, IosDeliveredArtifacts.parse(IosDeliveredArtifacts.render(stamp)))
    // A stamp from another version is not "close enough"; it is not read.
    assertEquals(null, IosDeliveredArtifacts.parse("hotswan-ios-delivery-0\nfingerprint\n"))
    assertEquals(null, IosDeliveredArtifacts.parse(""))
    assertEquals(null, IosDeliveredArtifacts.parse("hotswan-ios-delivery-1\nfp\n/x\tnot-a-number\t1\n"))
    assertEquals(null, IosDeliveredArtifacts.read(File(tmp.root, "never-written.stamp")))
  }

  @Test
  fun `every uncertainty is a reason to do the work, and only an intact delivery is not`() {
    val dir = tmp.newFolder()
    val delivered = File(dir, "shared")
    delivered.writeBytes(ByteArray(64))
    val intact = IosDeliveredArtifacts.Stamp("fp", IosDeliveredArtifacts.identitiesOf(listOf(delivered)))

    assertEquals(null, IosDeliveredArtifacts.driftReason(intact, "fp"))
    assertTrue(IosDeliveredArtifacts.driftReason(null, "fp")!!.contains("no delivery"))
    assertTrue(IosDeliveredArtifacts.driftReason(intact, "other")!!.contains("changed"))
    assertTrue(
      "a delivery that delivered nothing proves nothing",
      IosDeliveredArtifacts.driftReason(IosDeliveredArtifacts.Stamp("fp", emptyList()), "fp") != null,
    )

    // The two tampering cases this exists for, and they are the ones a marker file gets wrong.
    delivered.delete()
    val gone = IosDeliveredArtifacts.driftReason(intact, "fp")
    assertTrue("a deleted artifact must be noticed: $gone", gone!!.contains("no longer there"))

    // Written again, immediately, with content of exactly the same length: at File.lastModified's
    // millisecond resolution this is the same identity, which is why nanoseconds are read instead.
    delivered.writeBytes(ByteArray(64))
    assertTrue(
      "same length, written again — still not the file that was delivered",
      IosDeliveredArtifacts.driftReason(intact, "fp")!!.contains("replaced"),
    )
  }

  // ── the framework link ───────────────────────────────────────────────────────────────────────────

  /** A 64-bit Mach-O header; filetype 6 is `MH_DYLIB`, what `-produce framework` emits. */
  private fun machO(fileType: Int): ByteArray = byteArrayOf(
    0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(),
    0x0C, 0x00, 0x00, 0x01,
    0x00, 0x00, 0x00, 0x00,
    fileType.toByte(), 0x00, 0x00, 0x00,
  )

  private fun cacheDylib(layout: IosDynamicCacheLayout, root: File, unique: String): File {
    val bin = File(File(root, layout.cacheDirectoryName(unique, false)), "bin")
    bin.mkdirs()
    return File(bin, "lib$unique-cache.dylib").apply { writeBytes(ByteArray(16)) }
  }

  private fun frameworkTask(cacheRoot: File, framework: File): HotSwanIosDynamicFrameworkTask {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanFrameworkProbe", HotSwanIosDynamicFrameworkTask::class.java).get()
    task.cacheRoot.set(cacheRoot)
    task.outputFramework.set(framework)
    task.targetName.set("iosSimulatorArm64")
    return task
  }

  @Test
  fun `the framework relinks until it has delivered one, and then stops`() {
    val cacheRoot = tmp.newFolder("dyncache")
    val layout = IosDynamicCacheLayout(cacheRoot)
    val dep = cacheDylib(layout, layout.deps, "stdlib")
    val framework = File(tmp.newFolder(), "shared.framework")
    framework.mkdirs()
    val binary = File(framework, "shared")
    val task = frameworkTask(cacheRoot, framework)

    // Nothing linked yet: there is no binary at all, so the causal question answers first.
    assertTrue(
      "an absent framework is not a delivered one",
      task.relinkReason()!!.contains("not a 64-bit Mach-O image"),
    )

    binary.writeBytes(machO(fileType = 6) + ByteArray(48))
    assertTrue(
      "a dynamic framework nobody recorded is still not a delivery",
      task.relinkReason()!!.contains("no delivery"),
    )

    task.recordDelivery()
    assertEquals("the framework it just delivered must not be linked again", null, task.relinkReason())

    // ── and now the three ways it stops being that framework ────────────────────────────────────────
    val recorded = binary.readBytes()
    binary.writeBytes("!<arch>\ndebug.o/".toByteArray())
    assertTrue(
      "KGP's own link task writes a STATIC archive to this very path — that is not skippable",
      task.relinkReason()!!.contains("static `ar` archive"),
    )

    binary.writeBytes(recorded)
    task.recordDelivery()
    binary.delete()
    assertTrue("a deleted framework must be linked again", task.relinkReason() != null)

    binary.writeBytes(recorded)
    task.recordDelivery()
    assertEquals(null, task.relinkReason())
    dep.setLastModified(dep.lastModified() + 60_000)
    assertTrue(
      "a rebuilt cache dylib is a relink, and Gradle cannot see it — cacheRoot is @Internal",
      task.relinkReason()!!.contains("what it is built from changed"),
    )
  }

  @Test
  fun `the skip is wired to Gradle, and the link records what it delivered`() {
    // A producer with no consumer would be a silent no-op, so both halves are pinned by consequence:
    // the registered up-to-date spec is asked, and the task action is what arms it.
    val cacheRoot = tmp.newFolder("dyncache")
    cacheDylib(IosDynamicCacheLayout(cacheRoot), IosDynamicCacheLayout(cacheRoot).deps, "stdlib")
    val framework = File(tmp.newFolder(), "shared.framework")
    framework.mkdirs()
    File(framework, "shared").writeBytes(machO(fileType = 6) + ByteArray(48))
    val task = frameworkTask(cacheRoot, framework)
    val spec = (task.outputs as TaskOutputsInternal).upToDateSpec

    assertFalse("nothing has been delivered yet, so the task may not be up to date", spec.isSatisfiedBy(task))
    task.recordDelivery()
    assertTrue("…and once it has, it must be", spec.isSatisfiedBy(task))

    // Sliced to the action's own body. Searching the whole file would also match the declaration of
    // `recordDelivery` itself, which would make this assertion pass even with the call deleted.
    val action = taskSource("HotSwanIosDynamicFrameworkTask.kt")
      .substringAfter("public fun linkFramework() {")
      .substringBefore("\n  }")
    assertTrue("the link must record what it delivered: <$action>", action.contains("recordDelivery()"))
    assertTrue(
      "…after linking it, never before",
      action.indexOf("driver.linkFramework(") < action.indexOf("recordDelivery()"),
    )
  }

  // ── the bundle ───────────────────────────────────────────────────────────────────────────────────

  /**
   * A real Mach-O dylib. The packaging step runs `install_name_tool` and `codesign` for real, and
   * neither accepts a hand-written header, so the closure these tests package is made of copies of
   * one, which is also what makes the delivered identities real ones.
   */
  private fun realDylib(): File = requireNotNull(
    File(System.getProperty("java.home"), "lib").listFiles()
      ?.firstOrNull { it.isFile && it.name.endsWith(".dylib") },
  ) { "no Mach-O dylib under ${System.getProperty("java.home")}/lib to build a fixture from" }

  private fun realCacheDylib(layout: IosDynamicCacheLayout, root: File, unique: String): File {
    val bin = File(File(root, layout.cacheDirectoryName(unique, false)), "bin")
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

  /**
   * Wired the way Xcode's own build phase reaches it, from `BUILT_PRODUCTS_DIR`/`WRAPPER_NAME`,
   * which is the path that runs on a developer's machine and the one where the bundle seal is
   * Xcode's rather than ours.
   */
  private fun packagingTask(cacheRoot: File, framework: File, bundle: File): HotSwanIosDynamicCachePackageTask {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanPackageProbe", HotSwanIosDynamicCachePackageTask::class.java).get()
    task.cacheRoot.set(cacheRoot)
    task.frameworkDirectory.set(framework)
    // The delivery the framework task records when its dynamic link succeeds. The two tasks have to
    // agree, so a fixture that skipped it would be refused before anything it asserts.
    IosDeliveredArtifacts.write(
      iosDeliveredFrameworkStamp(cacheRoot),
      IosDeliveredArtifacts.Stamp(
        inputs = "irrelevant",
        delivered = IosDeliveredArtifacts.identitiesOf(listOf(File(framework, "shared"))),
      ),
    )
    task.buildEnvironment.set(
      mapOf(
        "WRAPPER_NAME" to bundle.name,
        "BUILT_PRODUCTS_DIR" to bundle.parentFile.path,
        "PLATFORM_NAME" to "iphonesimulator",
        "CONFIGURATION" to "Debug",
      ),
    )
    return task
  }

  @Test
  fun `an already-packaged bundle is left alone, and a tampered one is packaged again`() {
    val cacheRoot = tmp.newFolder("dyncache")
    val layout = IosDynamicCacheLayout(cacheRoot)
    realCacheDylib(layout, layout.deps, "stdlib")
    realCacheDylib(layout, layout.app, "ExampleApp.app:shared")
    val framework = realFramework()
    val bundle = File(tmp.newFolder("products"), "Example.app")
    val task = packagingTask(cacheRoot, framework, bundle)

    task.packageBundle()
    val cacheDir = IosDynamicFrameworkPackaging.cacheDir(bundle)
    assertTrue(File(cacheDir, "libstdlib-cache.dylib").isFile)

    // A sentinel inside the directory the packaging step clears first: it survives a skip and cannot
    // survive the work. No timing, no mtime resolution, no log scraping.
    val sentinel = File(cacheDir, "sentinel.txt").apply { writeText("x") }
    task.packageBundle()
    assertTrue("nothing changed, so nothing may be re-packaged", sentinel.isFile)

    // 1. the artifact is deleted: the case a marker file gets wrong.
    File(cacheDir, "libstdlib-cache.dylib").delete()
    task.packageBundle()
    assertTrue("a deleted dylib must come back", File(cacheDir, "libstdlib-cache.dylib").isFile)
    assertFalse("…which means the step ran", sentinel.isFile)

    // 2. the whole bundle is replaced: an Xcode clean, or a different destination.
    val sentinel2 = File(cacheDir, "sentinel.txt").apply { writeText("x") }
    IosDynamicFrameworkPackaging.frameworksDir(bundle).deleteRecursively()
    task.packageBundle()
    assertTrue("a wiped bundle must be packaged again", File(cacheDir, "libstdlib-cache.dylib").isFile)
    assertFalse(sentinel2.isFile)

    // 3. an input moves: a rebuilt cache dylib the bundle has never carried.
    val sentinel3 = File(cacheDir, "sentinel.txt").apply { writeText("x") }
    realCacheDylib(layout, layout.deps, "kotlinx-coroutines")
    task.packageBundle()
    assertTrue(File(cacheDir, "libkotlinx-coroutines-cache.dylib").isFile)
    assertFalse(sentinel3.isFile)
  }

  @Test
  fun `the witnesses still run on a build the packaging step skips`() {
    // The skip may not buy its seconds by giving up the refusal. A bundle that is already packaged,
    // whose framework then turns static, must still be refused rather than quietly skipped: the
    // developer's next Xcode build is exactly where that happens.
    val cacheRoot = tmp.newFolder("dyncache")
    val layout = IosDynamicCacheLayout(cacheRoot)
    realCacheDylib(layout, layout.deps, "stdlib")
    val framework = realFramework()
    val binary = File(framework, "shared")
    val bundle = File(tmp.newFolder("products"), "Example.app")
    val task = packagingTask(cacheRoot, framework, bundle)
    task.packageBundle()
    task.packageBundle()

    binary.writeBytes("!<arch>\ndebug.o/".toByteArray())
    val before = IosDynamicFrameworkPackaging.frameworksDir(bundle).listFiles()?.size ?: 0
    val failure = runCatching { task.packageBundle() }.exceptionOrNull()
    // Refused, but not a build failure (see IosDynamicFrameworkPackagingTest). On a no-op build the
    // witness must not be traded away for speed, checked here as "the step did not go on to package".
    assertEquals("a static framework must not fail the build: ${failure?.message}", null, failure)
    assertEquals(
      "…and a build the witness refuses may not have packaged anything new",
      before,
      IosDynamicFrameworkPackaging.frameworksDir(bundle).listFiles()?.size ?: 0,
    )
    assertTrue(
      IosDynamicFrameworkPackaging
        .nonDynamicFrameworkRefusal("!<arch>\ndebug.o/".toByteArray(), "shared.framework")
        .orEmpty()
        .contains("static `ar` archive"),
    )

    val body = taskSource("HotSwanIosDynamicCachePackageTask.kt")
    val witnessAt = body.indexOf("nonDynamicFrameworkRefusal")
    val skipAt = body.indexOf("IosDeliveredArtifacts.driftReason")
    assertTrue("the witness must be consulted", witnessAt > 0)
    assertTrue("…before the skip can return", skipAt > witnessAt)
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
}
