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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Embedding a dynamic Kotlin framework plus its cache closure into an `.app`. */
class IosDynamicFrameworkPackagingTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private fun cache(layout: IosDynamicCacheLayout, dir: File, unique: String, bytes: Int): File {
    val bin = File(File(dir, layout.cacheDirectoryName(unique, false)), "bin")
    bin.mkdirs()
    val f = File(bin, "lib$unique-cache.dylib")
    // A real 64-bit MH_DYLIB header, padded to the requested size: packaging refuses to ship a closure
    // carrying an image `dyld` could never load, so a zero-byte fixture would be refused for an
    // unrelated reason.
    f.writeBytes(
      if (bytes >= 16) machOHeader(fileType = 6) + ByteArray(bytes - 16) else ByteArray(bytes),
    )
    // a .dSYM bundle always sits beside a cache dylib and must never be packaged
    File(bin, "lib$unique-cache.dylib.dSYM/Contents/Resources/DWARF").mkdirs()
    File(bin, "lib$unique-cache.dylib.dSYM/Contents/Resources/DWARF/x.dylib").writeBytes(ByteArray(4))
    return f
  }

  @Test
  fun `cacheDylibsOf collects deps and app but never dSYM payloads`() {
    val layout = IosDynamicCacheLayout(tmp.root)
    cache(layout, layout.deps, "stdlib", 10)
    cache(layout, layout.deps, "androidx.compose.runtime:runtime", 20)
    cache(layout, layout.app, "ExampleApp.app:shared", 30)
    val found = IosDynamicFrameworkPackaging.cacheDylibsOf(layout)
    assertEquals(3, found.size)
    assertTrue(found.none { it.path.contains(".dSYM") })
    assertEquals(found.map { it.name }.sorted(), found.map { it.name })
  }

  @Test
  fun `the plan embeds the framework and every cache under Frameworks`() {
    val layout = IosDynamicCacheLayout(tmp.root)
    val a = cache(layout, layout.deps, "stdlib", 10)
    val b = cache(layout, layout.app, "ExampleApp.app:shared", 30)
    val app = tmp.newFolder("Example.app")
    val fw = tmp.newFolder("shared.framework")

    val plan = IosDynamicFrameworkPackaging.plan(
      appBundle = app,
      frameworkDir = fw,
      cacheDylibs = listOf(a, b),
      appDebugDylib = File(app, "Example.debug.dylib"),
    )
    assertEquals(3, plan.copies.size)
    assertEquals(File(app, "Frameworks/shared.framework"), plan.copies.first().to)
    val cacheDir = IosDynamicFrameworkPackaging.cacheDir(app)
    assertEquals(File(app, "Frameworks/hotswan-caches"), cacheDir)
    assertTrue(plan.copies.drop(1).all { it.to.parentFile == cacheDir })
    assertEquals(2, plan.cacheImageCount)
    assertEquals(40L, plan.cacheBytes)
  }

  @Test
  fun `nested code is signed before the bundle that contains it`() {
    val layout = IosDynamicCacheLayout(tmp.root)
    val a = cache(layout, layout.deps, "stdlib", 1)
    val app = tmp.newFolder("Example.app")
    val fw = tmp.newFolder("shared.framework")
    val debugDylib = File(app, "Example.debug.dylib")

    val plan = IosDynamicFrameworkPackaging.plan(app, fw, listOf(a), debugDylib)
    // dyld rejects a re-linked but unsigned debug dylib with "Trying to load an unsigned library",
    // and signing the bundle alone does not fix it.
    assertEquals(app, plan.signOrder.last())
    assertEquals(debugDylib, plan.signOrder[plan.signOrder.size - 2])
    val fwIndex = plan.signOrder.indexOf(File(app, "Frameworks/shared.framework"))
    val cacheIndex = plan.signOrder.indexOfFirst { it.parentFile?.name == "hotswan-caches" }
    assertTrue("cache dylibs sign before the framework", cacheIndex < fwIndex)
    assertTrue("the framework signs before the bundle", fwIndex < plan.signOrder.lastIndex)
  }

  @Test
  fun `an app without a split debug dylib simply omits that signing step`() {
    val layout = IosDynamicCacheLayout(tmp.root)
    val a = cache(layout, layout.deps, "stdlib", 1)
    val app = tmp.newFolder("Example.app")
    val plan = IosDynamicFrameworkPackaging.plan(app, tmp.newFolder("shared.framework"), listOf(a))
    assertEquals(app, plan.signOrder.last())
    assertEquals(3, plan.signOrder.size)
  }

  @Test
  fun `headers and modules are declared strippable from the embedded framework`() {
    assertEquals(
      listOf("Headers", "Modules"),
      IosDynamicFrameworkPackaging.STRIPPED_FROM_EMBEDDED_FRAMEWORK,
    )
  }

  // ── the bundle that takes the closure and can never load a delta ──────────────────────────────

  @Test
  fun `THE SILENT GREEN — a statically linked app binary is refused by name, not packaged`() {
    // An app binary linked against KGP's static framework cannot load any delta (`symbol not found in
    // flat namespace`), yet a packaged bundle looks correct. The decision was made at Xcode's link
    // time, so packaging must refuse it by name instead of reporting success.
    val refusal = IosDynamicFrameworkPackaging.staticallyLinkedBundleRefusal(
      appBinaryLoadCommands = listOf(
        "/usr/lib/libSystem.B.dylib",
        "/System/Library/Frameworks/Foundation.framework/Foundation",
      ),
      frameworkDirectoryName = "shared.framework",
    )
    assertTrue("a bundle that cannot load a delta must be refused", refusal != null)
    assertTrue(
      "…and the reason must name the load command that is missing",
      refusal!!.contains("@rpath/shared.framework/shared"),
    )
    assertTrue(
      "…and the remedy, since the build phase passes no -P of its own",
      refusal.contains("build once more and it will"),
    )
  }

  // ── the causal witness: the same question, asked before Xcode's link instead of after it ───────

  @Test
  fun `the CAUSAL witness accepts a dynamic Mach-O and refuses a static archive by name`() {
    // Xcode's only Gradle hook runs before Sources, Frameworks and Embed Frameworks, so the app binary does
    // not exist yet when packaging runs. The framework handed to Xcode does, and it decides the outcome: a
    // dynamic image is MH_DYLIB and gets an `@rpath` load command; a static one is an `ar` archive.
    assertEquals(
      "a real MH_DYLIB header is exactly what a delta needs and must not be refused",
      null,
      IosDynamicFrameworkPackaging.nonDynamicFrameworkRefusal(machOHeader(fileType = 6), "shared.framework"),
    )
    val static = IosDynamicFrameworkPackaging
      .nonDynamicFrameworkRefusal("!<arch>\ndebug.o/       ".toByteArray(), "shared.framework")
    assertTrue("a static framework must be refused", static != null)
    assertTrue("…and named as the archive it is", static!!.contains("static `ar` archive"))
    assertTrue(
      "…and it must carry the remedy that actually reaches every invocation",
      static.contains("build once more and it will"),
    )
  }

  @Test
  fun `the CAUSAL witness fails CLOSED on everything it cannot recognise`() {
    // "I cannot tell" may not package a closure that may never resolve. Each of these is a real shape.
    val cases = mapOf(
      "an executable, not a library" to machOHeader(fileType = 2),
      "a relocatable object" to machOHeader(fileType = 1),
      "a FAT archive — konanc emits one architecture, so this means something else built it" to
        byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()) + ByteArray(12),
      "an empty file" to ByteArray(0),
      "a truncated header" to machOHeader(fileType = 6).copyOf(8),
      "a 32-bit image" to byteArrayOf(0xCE.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte()) + ByteArray(12),
    )
    for ((what, header) in cases) {
      assertTrue(
        "$what must be REFUSED, not packaged",
        IosDynamicFrameworkPackaging.nonDynamicFrameworkRefusal(header, "shared.framework") != null,
      )
    }
  }

  @Test
  fun `machOHeaderOf never throws, whatever it is pointed at`() {
    assertEquals(0, IosDynamicFrameworkPackaging.machOHeaderOf(File(tmp.root, "absent")).size)
    assertEquals(0, IosDynamicFrameworkPackaging.machOHeaderOf(tmp.newFolder()).size)
    val real = File(tmp.root, "shared").apply { writeBytes(machOHeader(fileType = 6) + ByteArray(64)) }
    assertEquals(
      null,
      IosDynamicFrameworkPackaging.nonDynamicFrameworkRefusal(
        IosDynamicFrameworkPackaging.machOHeaderOf(real),
        "shared.framework",
      ),
    )
  }

  // ── Xcode's own environment locates the bundle and decides whether to package ─────────────────

  @Test
  fun `the app bundle comes from Xcode's own variables, so nobody has to find the DerivedData path`() {
    assertEquals(
      File("/dd/Build/Products/Debug-iphonesimulator", "Example.app"),
      IosDynamicFrameworkPackaging.xcodeAppBundleOrNull(
        mapOf(
          "BUILT_PRODUCTS_DIR" to "/dd/Build/Products/Debug-iphonesimulator",
          "WRAPPER_NAME" to "Example.app",
        ),
      ),
    )
    assertEquals(
      "TARGET_BUILD_DIR is the fallback for the older variable set",
      File("/dd/alt", "Example.app"),
      IosDynamicFrameworkPackaging.xcodeAppBundleOrNull(
        mapOf("TARGET_BUILD_DIR" to "/dd/alt", "WRAPPER_NAME" to "Example.app"),
      ),
    )
    // Not under Xcode: null, and the caller falls back to `-PhotswanIosAppBundle`, which still wins.
    for (partial in listOf(
      emptyMap(),
      mapOf("BUILT_PRODUCTS_DIR" to "/dd"),
      mapOf("WRAPPER_NAME" to "Example.app"),
      mapOf("BUILT_PRODUCTS_DIR" to "", "WRAPPER_NAME" to ""),
    )) {
      assertEquals(null, IosDynamicFrameworkPackaging.xcodeAppBundleOrNull(partial))
    }
  }

  @Test
  fun `a destination the topology is not for is a SKIP, never a failed Xcode build`() {
    // The packaging step hangs off `embedAndSignAppleFrameworkForXcode`, one task serving every destination
    // and configuration. A device or Release build must skip this step, never fail on it.
    val simulator = mapOf(
      "WRAPPER_NAME" to "Example.app",
      "PLATFORM_NAME" to "iphonesimulator",
      "CONFIGURATION" to "Debug",
    )
    assertEquals(null, IosDynamicFrameworkPackaging.xcodePackagingSkipReason(simulator))
    assertEquals(
      "not an Xcode build at all — the CLI case, answered by -PhotswanIosAppBundle",
      null,
      IosDynamicFrameworkPackaging.xcodePackagingSkipReason(mapOf("PLATFORM_NAME" to "iphoneos")),
    )
    val device = IosDynamicFrameworkPackaging
      .xcodePackagingSkipReason(simulator + ("PLATFORM_NAME" to "iphoneos"))
    assertTrue("a device build must skip", device != null)
    assertTrue("…and say which destination it was", device!!.contains("iphoneos"))
    val release = IosDynamicFrameworkPackaging
      .xcodePackagingSkipReason(simulator + ("CONFIGURATION" to "Release"))
    assertTrue("a Release build must skip", release != null)
    assertTrue(release!!.contains("Release"))
    // SDK_NAME is the fallback, and an Xcode build that names neither fails closed (skips).
    assertEquals(
      null,
      IosDynamicFrameworkPackaging.xcodePackagingSkipReason(
        mapOf("WRAPPER_NAME" to "K.app", "SDK_NAME" to "iphonesimulator26.0", "CONFIGURATION" to "Debug"),
      ),
    )
    assertTrue(
      "an Xcode build that names no platform cannot be shown to be a simulator one",
      IosDynamicFrameworkPackaging.xcodePackagingSkipReason(mapOf("WRAPPER_NAME" to "K.app")) != null,
    )
  }

  @Test
  fun `the TASK asks the causal witness, and asks it before it copies anything`() {
    // The tests above drive the pure function; this one pins that the task action actually calls it. On a
    // real task, a static framework must stop the step with nothing copied into the bundle.
    val cacheRoot = tmp.newFolder("dyncache")
    val layout = IosDynamicCacheLayout(cacheRoot)
    cache(layout, layout.deps, "stdlib", 16)
    val frameworkDir = tmp.newFolder("shared.framework")
    File(frameworkDir, "shared").writeBytes("!<arch>\ndebug.o/  ".toByteArray())
    val bundle = tmp.newFolder("Example.app")

    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanPackageProbe", HotSwanIosDynamicCachePackageTask::class.java).get()
    task.cacheRoot.set(cacheRoot)
    task.frameworkDirectory.set(frameworkDir)
    task.appBundle.set(bundle)

    // The witness stops the step but does not fail the build: with the topology on by default it fires on
    // the first build of any project whose app binary is still static, and that build must succeed.
    val failure = runCatching { task.packageBundle() }.exceptionOrNull()
    assertEquals("a static framework must not FAIL the build: ${failure?.message}", null, failure)
    assertTrue(
      "…and NOTHING may have been copied — the refusal has to come before the copy, or a bundle that " +
        "can never load a delta is left looking entirely correct",
      !IosDynamicFrameworkPackaging.frameworksDir(bundle).exists(),
    )
    // ...and the reason is still named, on the channel the user reads, with the file type in it.
    assertTrue(
      "the pure witness must still name the archive it saw",
      IosDynamicFrameworkPackaging
        .nonDynamicFrameworkRefusal("!<arch>\ndebug.o/  ".toByteArray(), "shared.framework")
        .orEmpty()
        .contains("static `ar` archive"),
    )

    // Positive control, so the assertion above cannot pass merely because the task never works: the same
    // task with a dynamic framework binary gets past the witness and reaches the copy.
    File(frameworkDir, "shared").writeBytes(machOHeader(fileType = 6) + ByteArray(32))
    // ...and the delivery the framework task records when its dynamic link succeeds, without which
    // packaging refuses a framework this build did not produce.
    IosDeliveredArtifacts.write(
      iosDeliveredFrameworkStamp(cacheRoot),
      IosDeliveredArtifacts.Stamp(
        inputs = "irrelevant",
        delivered = IosDeliveredArtifacts.identitiesOf(listOf(File(frameworkDir, "shared"))),
      ),
    )
    runCatching { task.packageBundle() }
    assertTrue(
      "a dynamic framework must be packaged, not refused",
      File(IosDynamicFrameworkPackaging.cacheDir(bundle), "libstdlib-cache.dylib").isFile,
    )
  }

  /** A 64-bit Mach-O header: `MH_MAGIC_64`, cputype, cpusubtype, then the filetype this check reads. */
  private fun machOHeader(fileType: Int): ByteArray = byteArrayOf(
    0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(),
    0x0C, 0x00, 0x00, 0x01,
    0x00, 0x00, 0x00, 0x00,
    fileType.toByte(), 0x00, 0x00, 0x00,
  )

  @Test
  fun `the dynamic topology packages, and the check keys on the load command rather than a guess`() {
    // A working app binary records the framework by @rpath. Nothing here may key on size or on the
    // framework being present in the bundle: this task is what puts it there.
    assertEquals(
      null,
      IosDynamicFrameworkPackaging.staticallyLinkedBundleRefusal(
        appBinaryLoadCommands = listOf(
          "@rpath/shared.framework/shared",
          "/usr/lib/libSystem.B.dylib",
        ),
        frameworkDirectoryName = "shared.framework",
      ),
    )
    // A different framework's load command must not satisfy it: an app can embed several.
    assertTrue(
      IosDynamicFrameworkPackaging.staticallyLinkedBundleRefusal(
        appBinaryLoadCommands = listOf("@rpath/other.framework/other"),
        frameworkDirectoryName = "shared.framework",
      ) != null,
    )
    // Nor may a prefix or a differently-rooted path: `dyld` compares the whole string.
    for (near in listOf(
      "@rpath/shared.framework/shared.debug",
      "@executable_path/Frameworks/shared.framework/shared",
      "@rpath/shared.framework",
    )) {
      assertTrue(
        "`$near` is not the load command dyld will follow",
        IosDynamicFrameworkPackaging.staticallyLinkedBundleRefusal(
          appBinaryLoadCommands = listOf(near),
          frameworkDirectoryName = "shared.framework",
        ) != null,
      )
    }
  }

  @Test
  fun `the check runs BEFORE anything is copied, and an unreadable binary is refused`() {
    // Order matters: running the check after the copies would still refuse, but only after writing the
    // whole closure into the user's app bundle. A binary whose load commands cannot be read is refused
    // rather than assumed good.
    val body = taskBody("public fun packageBundle()")
    val checkAt = body.indexOf("staticallyLinkedBundleRefusal")
    val copyAt = body.indexOf("for (copy in plan.copies)")
    assertTrue("the refusal must be consulted", checkAt > 0)
    assertTrue("…before the first copy", checkAt in 1 until copyAt)
    assertTrue(
      "an unreadable app binary must throw, never read as `no refusal`",
      body.contains("getOrElse") && !body.contains("readImage(appBinary).loadCommands }.getOrNull()"),
    )
  }

  /** [signature]'s body from the packaging task, comments stripped and whitespace collapsed. */
  private fun taskBody(signature: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, TASK_SOURCE_REL).takeIf { it.isFile }
        ?: File(dir, "interpreter-compiler-gradle/$TASK_SOURCE_REL").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue("HotSwanIosDynamicCachePackageTask.kt not found", source != null)
    val code = buildString {
      for (raw in source!!.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        append(raw)
        append('\n')
      }
    }
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist", from > 0)
    return code.substring(from).replace(Regex("""\s+"""), " ")
  }

  private companion object {
    const val TASK_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "HotSwanIosDynamicCachePackageTask.kt"
  }
}
