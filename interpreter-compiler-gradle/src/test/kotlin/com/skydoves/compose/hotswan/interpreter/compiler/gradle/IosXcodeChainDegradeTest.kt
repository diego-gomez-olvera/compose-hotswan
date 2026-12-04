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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Nothing on the default Xcode chain may fail the developer's build.
 *
 * The dynamic-cache topology is the default on the iOS simulator, and the promise that makes a default
 * defensible is that every cache or link failure degrades to a named refusal. The chain hangs off
 * `embedAndSignAppleFrameworkForXcode`, so a throw anywhere on it could turn an ordinary `⌘R` red over
 * a reload feature the developer may not have been using.
 *
 * Each test here breaks one input and asserts both halves of the promise together: the call returns,
 * and the diagnosis is still carried (never swallowed). The two sites that must keep failing
 * (relocation and signing, which write into the `.app` in place) are pinned by their own tests at the
 * bottom, because "keeps failing" has to be as deliberate as the degrades.
 */
class IosXcodeChainDegradeTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  // ── a klib, as this leg's own tests build one ────────────────────────────────────────────────────

  private fun dirKlib(name: String, uniqueName: String, vararg depends: String): File {
    val root = tmp.newFolder(name)
    File(root, "default").mkdirs()
    File(root, "default/manifest").writeText(
      "unique_name=${uniqueName.replace(":", "\\:")}\n" +
        "depends=${depends.joinToString(" ")}\n",
    )
    return root
  }

  /** A driver over a one-library closure, with a `konanHome` the caller decides the fate of. */
  private fun driver(
    cacheRoot: File,
    app: File,
    konanHome: File,
    extraLibraries: List<File> = emptyList(),
    concurrency: Int = 1,
  ): IosDynamicCacheDriver = IosDynamicCacheDriver(
    layout = IosDynamicCacheLayout(cacheRoot),
    closure = IosKlibClosure.resolve(libraries = listOf(app) + extraLibraries, roots = listOf(app)),
    konanHome = konanHome,
    target = "ios_simulator_arm64",
    appKlib = app,
    appUniqueName = "app",
    stubFrameworkDir = null,
    archiveExtractRoot = tmp.newFolder(),
    backendThreads = null,
    log = {},
    cacheBuildConcurrency = concurrency,
  )

  /** A cache directory that already exists and is non-empty: what makes `-Xadd-cache` a silent no-op. */
  private fun plantCache(layout: IosDynamicCacheLayout, purpose: IosCachePurpose, unique: String) {
    val dir = File(layout.directories(purpose).last(), layout.cacheDirectoryName(unique, perFile = false))
    dir.mkdirs()
    File(dir, "metadata.properties").writeText("planted")
  }

  // ── site 2: the sequential branch of a cache build ───────────────────────────────────────────────

  /**
   * `IosDynamicCacheLayout.requireAddCacheWillRun` raises on a cache that would silently no-op. The
   * concurrent branch of `runLevel`, the sequential branch and `buildAppCache` must all turn that into a
   * failed build result, because which branch runs is decided by a dependency level's size, which no
   * consumer chose or can see.
   */
  @Test
  fun `an add-cache that would silently no-op is a failed cache build, not a thrown build`() {
    val cacheRoot = tmp.newFolder("cache")
    val layout = IosDynamicCacheLayout(cacheRoot)
    val app = dirKlib("appklib", "app")
    plantCache(layout, IosCachePurpose.APP, "app") // visible on `app/`'s read path via `deps/`

    val build = driver(cacheRoot, app, konanHome = tmp.newFolder("konan")).buildAppCache()

    assertFalse("the build must not be reported as succeeded", build.succeeded)
    assertEquals("app", build.uniqueName)
    assertTrue(
      "the diagnosis must survive the degrade, not be swallowed: ${build.failure}",
      build.failure!!.contains("SILENTLY NO-OP"),
    )
  }

  /**
   * The broader half: `konanc` is launched with `ProcessBuilder`, which throws `IOException` when the
   * binary is not there at all, and a `konanHome` that does not resolve is exactly the shape a leaf
   * module or a relocated Kotlin/Native distribution produces.
   */
  @Test
  fun `a konanHome with no konanc is a failed cache build, not an escaped IOException`() {
    val cacheRoot = tmp.newFolder("cache")
    val app = dirKlib("appklib", "app")

    val build = driver(cacheRoot, app, konanHome = File(tmp.root, "does-not-exist")).buildAppCache()

    assertFalse(build.succeeded)
    assertTrue(
      "the failure must name what went wrong: ${build.failure}",
      build.failure!!.isNotBlank(),
    )
  }

  /** The dependency half, forced down the sequential branch (`cacheBuildConcurrency = 1`). */
  @Test
  fun `the sequential dependency branch degrades exactly like the concurrent one`() {
    val cacheRoot = tmp.newFolder("cache")
    val dep = dirKlib("depklib", "dep")
    val app = dirKlib("appklib2", "app")

    val builds = driver(
      cacheRoot,
      app,
      konanHome = File(tmp.root, "does-not-exist"),
      extraLibraries = listOf(dep),
      concurrency = 1,
    ).buildDependencyCaches()

    assertEquals(listOf("dep"), builds.map { it.uniqueName })
    assertFalse("the sequential branch must return data, never throw", builds.single().succeeded)
  }

  // ── site 3: the framework link task's `newDriver()` ──────────────────────────────────────────────

  /**
   * `HotSwanIosDynamicFrameworkTask` degrades a link failure by name, and the `newDriver()` call ahead
   * of that `when` must degrade too: `newDriver()` refuses with `IosDynamicCacheUnavailable` for every
   * module that legitimately has no topology, which is most modules of most consumers.
   */
  @Test
  fun `the framework task skips by name when the module has no klib to build from`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanFrameworkDegradeProbe", HotSwanIosDynamicFrameworkTask::class.java).get()
    task.cacheRoot.set(tmp.newFolder("cache"))
    task.targetName.set("iosSimulatorArm64")
    task.outputFramework.set(File(tmp.newFolder("out"), "shared.framework"))
    // appKlibFiles deliberately left empty: the first of `iosDynamicCacheDriver`'s four refusals.

    task.linkFramework() // must not throw

    assertNull(
      "a skipped link must NOT record a delivery — the stamp is how the next build tells our " +
        "framework from KGP's",
      IosDeliveredArtifacts.read(task.stampFile()),
    )
  }

  // ── site 1: the clang stub generator, on every Xcode sim-Debug build ─────────────────────────────

  /**
   * The stub task is a `dependsOn` of both the reload framework's link and `HotSwanIosDynamicCacheTask`,
   * and the second edge is what puts it on `embedAndSignAppleFrameworkForXcode`, so a `clang` failure
   * must degrade rather than throw.
   *
   * The failure is forced by giving the task an output path whose parent is a regular file, so both
   * `mkdirs()` and clang's `-o` fail, which is the same observable outcome as an absent toolchain
   * (`runProcess` reports exit `-1` for a binary it cannot launch) without depending on the machine not
   * having Xcode.
   */
  @Test
  fun `a stub that cannot be built turns the reload legs off, never the developer's build`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanStubDegradeProbe", HotReloadIosStubTask::class.java).get()
    val blocker = File(tmp.newFolder("blocked"), "not-a-directory").apply { writeText("x") }
    task.stubOutputDir.set(File(blocker, "stubs"))
    task.targetName.set("iosSimulatorArm64")
    task.klibFiles.from(cinteropKlib("HotSwanNoSuchHostFramework"))

    task.generate() // must not throw

    assertTrue(
      "the degrade must be recorded, or the next build would skip this task for ever",
      task.degradedStubMarker().isFile,
    )
    assertFalse(
      "a degraded run must force a re-run: the remedy (`xcode-select --install`) changes no declared input",
      HotReloadIosStubTask.NoStubDegradedLastTime().isSatisfiedBy(task),
    )
  }

  /** A successful run must clear the record, or the task could never become UP-TO-DATE again. */
  @Test
  fun `a run with nothing to stub clears a previous degrade`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanStubClearProbe", HotReloadIosStubTask::class.java).get()
    task.stubOutputDir.set(tmp.newFolder("stubs"))
    task.targetName.set("iosSimulatorArm64")
    task.degradedStubMarker().apply { parentFile.mkdirs() }.writeText("stale")

    task.generate() // no klibs at all ⇒ nothing referenced ⇒ nothing to stub

    assertFalse(task.degradedStubMarker().isFile)
    assertTrue(HotReloadIosStubTask.NoStubDegradedLastTime().isSatisfiedBy(task))
  }

  /** A dir-form klib whose manifest asks the linker for one non-system host framework. */
  private fun cinteropKlib(framework: String): File {
    val root = tmp.newFolder("cinterop-$framework")
    File(root, "default").mkdirs()
    File(root, "default/manifest").writeText(
      "unique_name=cinterop\ndepends=\nlinkerOpts=-framework $framework\n",
    )
    return root
  }

  // ── the degrade must be atomic ───────────────────────────────────────────────────────────────────
  //
  // A degrade is only a degrade while what it leaves behind is what the ordinary build would have left.
  // Otherwise one corrupt cache dylib yields `** BUILD SUCCEEDED **`, the "topology is off" lines, and an
  // app that dies at launch with dyld's "Library missing".

  /** A framework task whose `konanc` cannot be launched, so its link refuses for real. */
  private fun refusingFrameworkTask(cacheRoot: File, framework: File): HotSwanIosDynamicFrameworkTask {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanFrameworkTx${framework.parentFile.name}", HotSwanIosDynamicFrameworkTask::class.java)
      .get()
    task.cacheRoot.set(cacheRoot)
    task.targetName.set("iosSimulatorArm64")
    task.outputFramework.set(framework)
    task.appKlibFiles.from(dirKlib("txapp-${framework.parentFile.name}", "app"))
    task.konanHome.set(File(tmp.root, "no-such-konan-distribution"))
    return task
  }

  /** A 64-bit Mach-O header; filetype 6 is `MH_DYLIB`, what `-produce framework` emits. */
  private fun machO(fileType: Int): ByteArray = byteArrayOf(
    0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(),
    0x0C, 0x00, 0x00, 0x01,
    0x00, 0x00, 0x00, 0x00,
    fileType.toByte(), 0x00, 0x00, 0x00,
  )

  private fun plantFramework(dir: File, bytes: ByteArray): File {
    dir.mkdirs()
    return File(dir, dir.name.removeSuffix(".framework")).apply { writeBytes(bytes) }
  }

  /**
   * The framework degrade must put the ordinary framework back, not leave HotSwan's own behind.
   *
   * On every rebuild, what is at KGP's output path is HotSwan's own dynamic framework from the previous
   * run, and it loads its cache closure by `@rpath`: the closure this build just failed to produce.
   */
  @Test
  fun `a refused relink gives the ordinary framework back instead of stranding HotSwan's own`() {
    val cacheRoot = tmp.newFolder("dyncache-restore")
    val framework = File(tmp.newFolder("bin-restore"), "shared.framework")
    val binary = plantFramework(framework, machO(fileType = 6) + ByteArray(48))
    val task = refusingFrameworkTask(cacheRoot, framework)
    task.recordDelivery() // ...as a previous, successful build left it
    // …and that build kept the framework it displaced, which is what makes the degrade recoverable.
    plantFramework(
      iosOrdinaryFrameworkShadow(cacheRoot, framework.name),
      "!<arch>\ndebug.o/          ".toByteArray(),
    )

    task.linkFramework() // must not throw

    assertTrue(
      "the ordinary framework must be back at KGP's output path, not HotSwan's stale dynamic one: " +
        binary.readBytes().take(8),
      binary.readBytes().decodeToString().startsWith("!<arch>"),
    )
    assertNull(
      "and no delivery may still stand over it, or the packaging step would ship its closure",
      IosDeliveredArtifacts.read(task.stampFile()),
    )
  }

  /**
   * The half that makes the rollback possible: the ordinary framework is moved aside, not deleted, and
   * only when it is the ordinary one.
   *
   * Both halves matter and they fail in opposite directions. Not keeping it leaves nothing to hand
   * back, so every degrade after the first delivery becomes a red build; keeping HotSwan's own
   * framework would hand back a dynamic framework as though it were the ordinary one.
   */
  @Test
  fun `the ordinary framework is kept when HotSwan displaces it, and never HotSwan's own`() {
    val output = File(tmp.newFolder("bin-custody"), "shared.framework")
    val shadow = File(tmp.newFolder("custody"), "shared.framework")
    plantFramework(output, "!<arch>\ndebug.o/  ".toByteArray())

    IosOrdinaryFramework(shadow, outputIsHotSwansOwn = false).displace(output)

    assertFalse("the output has to be empty for the proven replacement", File(output, "shared").exists())
    assertTrue("…and KGP's own framework kept rather than deleted", File(shadow, "shared").isFile)

    // The next link displaces HotSwan's own framework, which must never become the thing handed back.
    plantFramework(output, machO(fileType = 6) + ByteArray(16))
    IosOrdinaryFramework(shadow, outputIsHotSwansOwn = true).displace(output)
    assertTrue(
      "what is kept must still be the ordinary framework, not the delivery that replaced it",
      File(shadow, "shared").readBytes().decodeToString().startsWith("!<arch>"),
    )

    assertTrue(IosOrdinaryFramework(shadow, outputIsHotSwansOwn = true).restore(output))
    assertTrue(File(output, "shared").readBytes().decodeToString().startsWith("!<arch>"))
    assertFalse(
      "and nothing may be left behind claiming to be a second ordinary framework",
      File(shadow, "shared").exists(),
    )
  }

  /**
   * And when there is nothing to give back, it fails: the same judgement as the relocate/sign half.
   *
   * A tree with a delivery in place but no kept framework has no honest degrade left: a green build
   * over a stranded dynamic framework is an app that cannot launch. The strand is removed so KGP's link
   * task has a missing output and relinks on the next build, which makes a red build here a hiccup
   * rather than a dead end.
   */
  @Test
  fun `with no ordinary framework kept, the relink FAILS and clears the way for the next build`() {
    val cacheRoot = tmp.newFolder("dyncache-strand")
    val framework = File(tmp.newFolder("bin-strand"), "shared.framework")
    plantFramework(framework, machO(fileType = 6) + ByteArray(48))
    val task = refusingFrameworkTask(cacheRoot, framework)
    task.recordDelivery()

    val failure = runCatching { task.linkFramework() }.exceptionOrNull()

    assertTrue(
      "a green build over a framework whose closure was never built is strictly worse than a red one",
      failure != null,
    )
    assertTrue(
      "the way out must be named: ${failure!!.message}",
      failure.message!!.contains("hotswanIosDynamicCache=false"),
    )
    assertFalse(
      "the stranded framework must be gone, or the next build's KGP link would still be up to date",
      File(framework, "shared").exists(),
    )
    assertNull(IosDeliveredArtifacts.read(task.stampFile()))
  }

  /**
   * And HotSwan's own framework has to be recognisable without the stamp, or the repair reproduces the
   * defect it fixes: with a missing or moved stamp, a HotSwan framework would read as "the ordinary one"
   * and be kept aside to be handed back on the next refusal. Only a HotSwan framework carries an
   * `LC_LOAD_DYLIB` into the dynamic-cache root, so that is the structural signal.
   *
   * Asserted by consequence: with no stamp and no kept framework, a refusal over a framework that is
   * recognisably HotSwan's must be the failure; reading it as ordinary would degrade and leave it in
   * place, which is the green build with the dead app.
   */
  @Test
  fun `HotSwan's own framework is recognised by what it loads, not only by the stamp`() {
    val cacheRoot = tmp.newFolder("dyncache-structural")
    val framework = File(tmp.newFolder("bin-structural"), "shared.framework")
    framework.mkdirs()
    val binary = File(framework, "shared")
    realDylib().copyTo(binary, overwrite = true)
    // A real `LC_LOAD_DYLIB` into the cache root, written with the real tool: the only signature that
    // separates a HotSwan framework from KGP's without a stamp to consult.
    val existing = IosMachOTools.readImage(binary).loadCommands.first { it.startsWith("/usr/lib") }
    IosMachOTools.run(
      listOf(
        "install_name_tool",
        "-change",
        existing,
        File(cacheRoot, "deps/libstdlib-cache/bin/libstdlib-cache.dylib").path,
        binary.path,
      ),
    )
    assertTrue(
      "fixture check: the load command must really be there",
      IosMachOTools.readImage(binary).loadCommands.any { it.startsWith(cacheRoot.path) },
    )
    val task = refusingFrameworkTask(cacheRoot, framework)
    // ...and deliberately no delivery stamp: the state a stamp-only check gets wrong.

    val failure = runCatching { task.linkFramework() }.exceptionOrNull()

    assertTrue(
      "a framework that loads the cache closure is HotSwan's, stamp or no stamp — degrading over it " +
        "is the green build with the dead app",
      failure != null,
    )
  }

  /**
   * A build that declared the tier off must not package it. The packaging step's other two witnesses
   * are both satisfied by a dynamic framework HotSwan delivered in an earlier build, so without this
   * check a degraded build would copy the closure into the developer's `.app` and log a success.
   */
  @Test
  fun `packaging refuses a framework this build did not deliver`() {
    val cacheRoot = tmp.newFolder("dyncache-agree")
    val layout = IosDynamicCacheLayout(cacheRoot)
    realCacheDylib(layout, layout.deps, "stdlib")
    realCacheDylib(layout, layout.app, "app:shared")
    val framework = realFramework()
    val bundle = File(tmp.newFolder("products-agree"), "Example.app")
    val task = packageTask("hotswanPackageAgreeProbe", cacheRoot, framework, bundle)

    // No delivery recorded: exactly what the framework task leaves behind when it degrades.
    task.packageBundle()

    assertFalse(
      "nothing may be copied into the .app for a topology this build declared OFF",
      File(bundle, "Frameworks").exists(),
    )

    // ...and the same bundle packages normally once the framework really is this build's delivery.
    IosDeliveredArtifacts.write(
      iosDeliveredFrameworkStamp(cacheRoot),
      IosDeliveredArtifacts.Stamp(
        inputs = "irrelevant",
        delivered = IosDeliveredArtifacts.identitiesOf(listOf(File(framework, "shared"))),
      ),
    )
    task.packageBundle()
    assertTrue(
      "the refusal must be about agreement, not about packaging being broken",
      File(bundle, "Frameworks/hotswan-caches").listFiles().orEmpty().size >= 2,
    )
  }

  /**
   * An image `dyld` could never load must not ship, even when everything else agrees: a cache dylib
   * overwritten with text passes every check that does not look inside the closure.
   */
  @Test
  fun `packaging refuses a cache closure carrying an image dyld could not load`() {
    val cacheRoot = tmp.newFolder("dyncache-corrupt")
    val layout = IosDynamicCacheLayout(cacheRoot)
    val corrupt = realCacheDylib(layout, layout.deps, "stately")
    realCacheDylib(layout, layout.app, "app:shared")
    val framework = realFramework()
    val bundle = File(tmp.newFolder("products-corrupt"), "Example.app")
    val task = packageTask("hotswanPackageCorruptProbe", cacheRoot, framework, bundle)
    IosDeliveredArtifacts.write(
      iosDeliveredFrameworkStamp(cacheRoot),
      IosDeliveredArtifacts.Stamp(
        inputs = "irrelevant",
        delivered = IosDeliveredArtifacts.identitiesOf(listOf(File(framework, "shared"))),
      ),
    )
    corrupt.writeText("CORRUPTED-NOT-A-MACHO")

    task.packageBundle()

    assertFalse(
      "shipping it would build green and then die at launch with `Library not loaded`",
      File(bundle, "Frameworks").exists(),
    )
    assertTrue(
      "and the closure must be judged by its Mach-O header, not by its name",
      IosDynamicFrameworkPackaging
        .unloadableCacheImageRefusal(listOf(corrupt))!!
        .contains("Library not loaded"),
    )
  }

  private fun packageTask(
    name: String,
    cacheRoot: File,
    framework: File,
    bundle: File,
  ): HotSwanIosDynamicCachePackageTask {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks.register(name, HotSwanIosDynamicCachePackageTask::class.java).get()
    task.cacheRoot.set(cacheRoot)
    task.frameworkDirectory.set(framework)
    // Xcode's own facts rather than `appBundle`, for the same reason the sibling below uses them: the
    // bundle seal is Xcode's inside a build phase, and `codesign` refuses a synthetic `.app` outright
    // ("bundle format unrecognized"). Nested code is still signed, which is the half under test.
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

  // ── sites 4 and 5: the two that must keep failing ────────────────────────────────────────────────

  /**
   * Relocation and signing write into the developer's `.app` in place, with no staging copy, and the
   * last thing they sign is the app's own `<App>.debug.dylib`. Half-done, the bundle builds green and
   * then dies at launch or on the first Kotlin call, so these must fail rather than degrade. The failure
   * must carry the way out for a developer whose toolchain, not whose code, is broken.
   */
  @Test
  fun `a packaging failure names the escape hatch and that nothing was recorded`() {
    val message = iosBundlePackagingFailure("Example.app", "codesign Example.debug.dylib failed (exit 1)")

    assertTrue(message.contains("Example.app"))
    assertTrue("the underlying diagnosis must survive", message.contains("codesign"))
    assertTrue(
      "a developer whose codesign is broken must be able to keep building",
      message.contains("hotswanIosDynamicCache=false"),
    )
    assertTrue(
      "and must be told the failure is recoverable rather than a corrupted bundle they have to clean",
      message.contains("packages the bundle again from scratch"),
    )
  }

  /**
   * The judgement itself, end to end and against real `install_name_tool` / `codesign`: a signing
   * failure must reach the developer as a red build carrying the way out, never as a skip that hands
   * them a bundle with unsigned nested code, which `dyld` refuses at launch with nothing in the build
   * log to connect it to.
   *
   * The failure is forced with a signing identity that cannot exist. (On a machine with no `codesign`
   * at all the process cannot even be launched, which arrives here as the same `GradleException`.)
   */
  @Test
  fun `a codesign that cannot run FAILS the build, with the way out and no recorded delivery`() {
    val cacheRoot = tmp.newFolder("dyncache")
    val layout = IosDynamicCacheLayout(cacheRoot)
    realCacheDylib(layout, layout.deps, "stdlib")
    realCacheDylib(layout, layout.app, "app:shared")
    val bundle = File(tmp.newFolder("products"), "Example.app")
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanPackageFailProbe", HotSwanIosDynamicCachePackageTask::class.java).get()
    task.cacheRoot.set(cacheRoot)
    val framework = realFramework()
    task.frameworkDirectory.set(framework)
    // Packaging refuses a framework this build did not deliver, so the fixture has to record one to
    // reach the relocate/sign step this test is actually about.
    IosDeliveredArtifacts.write(
      iosDeliveredFrameworkStamp(cacheRoot),
      IosDeliveredArtifacts.Stamp(
        inputs = "irrelevant",
        delivered = IosDeliveredArtifacts.identitiesOf(listOf(File(framework, "shared"))),
      ),
    )
    task.signingIdentity.set("hotswan-no-such-signing-identity")
    task.buildEnvironment.set(
      mapOf(
        "WRAPPER_NAME" to bundle.name,
        "BUILT_PRODUCTS_DIR" to bundle.parentFile.path,
        "PLATFORM_NAME" to "iphonesimulator",
        "CONFIGURATION" to "Debug",
      ),
    )

    val failure = runCatching { task.packageBundle() }.exceptionOrNull()

    assertTrue(
      "relocation and signing write into the .app IN PLACE — degrading here would ship a bundle that " +
        "builds green and dies at launch",
      failure != null,
    )
    assertTrue(
      "a red build is only acceptable if it carries the way out: ${failure!!.message}",
      failure.message!!.contains("hotswanIosDynamicCache=false"),
    )
    assertNull(
      "no delivery may be recorded, or the next build would skip the repackage this failure needs",
      IosDeliveredArtifacts.read(
        File(
          task.temporaryDir,
          HotSwanIosDynamicCachePackageTask.STAMP_PREFIX +
            IosDeliveredArtifacts.fingerprint(listOf(bundle.path)) +
            HotSwanIosDynamicCachePackageTask.STAMP_SUFFIX,
        ),
      ),
    )
  }

  /**
   * A real Mach-O dylib: `install_name_tool` and `codesign` accept no hand-written header. Same
   * fixture idiom as [IosNoOpBuildSkipTest].
   */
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
}
