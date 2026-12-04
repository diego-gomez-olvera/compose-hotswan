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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Which files the resident unit compiles: the ones whose text differs from the build the app runs, by the
 * same hash the delta derivation uses, so the two never disagree about what changed.
 */
class IosResidentCompileTest {

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private fun fp(text: String) = EmittedClassFingerprint.hash(text.toByteArray(Charsets.UTF_8))

  private fun manifest(vararg sources: Pair<String, String>, status: String = MANIFEST_STAMP_STATUS_OK): String =
    """{"schemaVersion": 4, "build": {"token": "t", "module": "m", "status": "$status", "sources": [""" +
      sources.joinToString(",") { (path, text) -> """{"path": "$path", "fp": "${fp(text)}"}""" } + "]}}"

  private fun dirty(manifest: String?, recorded: List<String>, disk: Map<String, String>) =
    IosResidentCompile.dirtySources(manifest, recorded, disk::get)

  @Test fun `only files whose text moved since the running build are compiled`() {
    val d = dirty(manifest("/a.kt" to "A1", "/b.kt" to "B1"), listOf("/a.kt", "/b.kt"), mapOf("/a.kt" to "A2", "/b.kt" to "B1"))
    assertEquals(IosResidentCompile.Dirty.Files(listOf("/a.kt")), d)
  }

  @Test fun `a file the running build did not have is compiled too`() {
    val d = dirty(manifest("/a.kt" to "A1"), listOf("/a.kt", "/new.kt"), mapOf("/a.kt" to "A1", "/new.kt" to "N"))
    assertEquals(IosResidentCompile.Dirty.Files(listOf("/new.kt")), d)
  }

  @Test fun `a file deleted since the running build is refused, not skipped`() {
    val d = dirty(manifest("/a.kt" to "A1", "/gone.kt" to "G"), listOf("/a.kt"), mapOf("/a.kt" to "A2"))
    assertTrue("$d", d is IosResidentCompile.Dirty.Refused && d.reason.contains("gone.kt"))
  }

  @Test fun `no manifest, or an unstamped one, is refused`() {
    assertTrue(dirty(null, emptyList(), emptyMap()) is IosResidentCompile.Dirty.Refused)
    assertTrue(dirty("""{"schemaVersion": 4}""", emptyList(), emptyMap()) is IosResidentCompile.Dirty.Refused)
    assertTrue(dirty(manifest("/a.kt" to "A", status = "degraded"), emptyList(), mapOf("/a.kt" to "A")) is IosResidentCompile.Dirty.Refused)
  }

  @Test fun `nothing moved is an empty unit, which the planner refuses by name`() {
    val d = dirty(manifest("/a.kt" to "A1"), listOf("/a.kt"), mapOf("/a.kt" to "A1"))
    assertEquals(IosResidentCompile.Dirty.Files(emptyList()), d)
  }

  /**
   * The snapshot of an installed build: a klib, and the argv, manifest and promotion set of the compile that made it.
   * Every refusal below is reached before any compiler runs.
   */
  private fun snapshot(
    sources: List<File>,
    promotion: String? = """{"schemaVersion": 1, "refused": false}""",
    libraries: List<File> = emptyList(),
  ): Pair<File, File> {
    val home = tmp.newFolder("installed")
    val klib = File(home, "shared").apply { mkdirs() }
    val sidecars = File(home, IosDynamicCacheDriver.INSTALLED_SIDECARS_DIR).apply { mkdirs() }
    val argv = listOf("-module-name", "app", "-library", "/konan/klib/common/stdlib", "-P", "plugin:x:promoteFileLocalRefs=true") +
      libraries.flatMap { listOf("-library", it.path) } + sources.map { it.path }
    File(sidecars, "resident-argv.txt").writeText(IosResidentArgv.encode(argv))
    File(sidecars, IosResidentInputs.FILE_NAME).writeText(IosResidentInputs.render(IosResidentInputs.stampsOf(argv)))
    File(sidecars, IosDynamicCacheDriver.INSTALLED_CLOSURE_NAME).writeText("/konan/klib/common/stdlib\n")
    File(sidecars, "op-stream-manifest.json").writeText(manifest(*sources.map { it.path to it.readText() }.toTypedArray()))
    promotion?.let { File(sidecars, "op-stream-promotion-set.json").writeText(it) }
    return klib to sidecars
  }

  private fun source(name: String, text: String): File = File(tmp.root, name).apply { writeText(text) }

  private fun refusal(outcome: IosResidentCompile.Outcome): String {
    assertTrue("expected a refusal: $outcome", outcome is IosResidentCompile.Outcome.Refused)
    return (outcome as IosResidentCompile.Outcome.Refused).reason
  }

  private fun compile(klib: File?, sidecars: File?, current: List<String>?) =
    IosResidentCompile.compile(klib, sidecars, current, tmp.newFolder(), tmp.newFolder()) {}

  @Test fun `the warm-up tries what a unit compiles alone first, then composables, smallest first`() {
    // The smallest composable is an `expect`, which a unit cannot compile without its `actual`.
    val expect = source("WarmExpect.kt", "package p\n\n@Composable\nexpect fun E()\n")
    val actual = source("WarmActual.kt", "package p\n\n@Composable\nactual fun E() {\n  // pad\n}\n")
    val small = source("WarmSmall.kt", "package p\n\n@Composable\nfun Small() {\n  // pad\n}\n")
    val big = source("WarmBig.kt", "package p\n\n@Composable\nfun B() {\n" + "  // pad\n".repeat(40) + "}\n")
    val plain = source("WarmPlain.kt", "package p\n\nval V = 1\n")
    val commented = source("WarmCommented.kt", "package p\n\n// a caller may expect a value\n@Composable\nfun C() {}\n")
    assertTrue("the precondition: the old rule's pick", expect.length() < small.length())
    fun read(path: String) = File(path).takeIf { it.isFile }?.readText()
    assertEquals(
      listOf(small, big, plain, expect, actual, commented).map { it.path },
      IosResidentCompile.warmUpSources(listOf(plain, commented, actual, big, expect, small, File("/gone/X.kt")).map { it.path }, ::read),
    )
    assertEquals(emptyList<String>(), IosResidentCompile.warmUpSources(listOf("/gone/X.kt"), ::read))
  }

  @Test fun `a warm-up source that does not compile costs one attempt, and a skip names it and the error`() {
    val sources = (1..4).map { source("WarmTry$it.kt", "package p\n\n@Composable\nfun T$it() {}\n" + "// pad\n".repeat(it)) }
    val (klib, sidecars) = warmUpInstall(sources)
    val tried = ArrayList<String>()
    fun failing(vararg bad: String): (File, List<String>, (String) -> Unit) -> ToolResult? = { _, argv, _ ->
      val unit = argv.last()
      tried += File(unit).name
      if (File(unit).name in bad) ToolResult(1, "$unit:4:1: error: it does not compile\nfun T() {}\n^^^\n") else ToolResult(0, "")
    }
    val warmed = IosResidentCompile.warmUp(klib, sidecars, tmp.newFolder(), failing("WarmTry1.kt")) {}
    assertEquals(listOf("WarmTry1.kt", "WarmTry2.kt"), tried)
    assertEquals(sources[1].path, (warmed as IosResidentCompile.WarmUp.Warmed).file)

    tried.clear()
    val skipped = IosResidentCompile.warmUp(klib, sidecars, tmp.newFolder(), failing("WarmTry1.kt", "WarmTry2.kt", "WarmTry3.kt")) {}
    assertEquals("three attempts, never the fourth", listOf("WarmTry1.kt", "WarmTry2.kt", "WarmTry3.kt"), tried)
    assertEquals(
      IosResidentCompile.WarmUp.Skipped("WarmTry3.kt did not compile alone (exit 1): ${sources[2].path}:4:1: error: it does not compile"),
      skipped,
    )

    tried.clear()
    val noWorker = IosResidentCompile.warmUp(klib, sidecars, tmp.newFolder(), { _, argv, _ ->
      tried += File(argv.last()).name
      null
    }) {}
    assertEquals("no worker is not a source's fault: no second attempt", listOf("WarmTry1.kt"), tried)
    assertEquals(IosResidentCompile.WarmUp.Skipped("the warm konan worker is not available"), noWorker)
  }

  @Test fun `the file the IDE has open is warmed first, when the installed build compiled it`() {
    val ranked = listOf("/p/Small.kt", "/p/Big.kt", "/p/Screen.kt")
    assertEquals(listOf("/p/Screen.kt", "/p/Small.kt", "/p/Big.kt"), IosResidentCompile.warmUpCandidates(ranked, "/p/x/../Screen.kt"))
    assertEquals("a file the build did not compile changes nothing", ranked, IosResidentCompile.warmUpCandidates(ranked, "/q/Other.kt"))
    assertEquals(ranked, IosResidentCompile.warmUpCandidates(ranked, null))
    assertEquals(ranked, IosResidentCompile.warmUpCandidates(ranked, " "))
  }

  @Test fun `the unit step compiles the preferred file and hands that unit on`() {
    val sources = (1..3).map { source("WarmPref$it.kt", "package p\n\n@Composable\nfun P$it() {}\n" + "// pad\n".repeat(it)) }
    val (klib, sidecars) = warmUpInstall(sources)
    val scratch = tmp.newFolder()
    val tried = ArrayList<String>()
    val warmed = IosResidentCompile.warmUp(
      klib,
      sidecars,
      scratch,
      { _, argv, _ ->
        tried += File(argv.last()).name
        ToolResult(0, "")
      },
      keepUnit = true,
      preferredSource = sources[2].path,
    ) {}
    assertEquals("the smallest file would be first without it", listOf("WarmPref3.kt"), tried)
    assertEquals(sources[2].path, (warmed as IosResidentCompile.WarmUp.Warmed).file)
    assertEquals(sources[2].path, File(scratch, "${IosResidentCompile.WARM_UP_DIR}/${IosResidentCompile.WARM_UP_UNIT_RECORD}").readLines()[0])
  }

  @Test fun `the compiler's first error line is what a skip quotes`() {
    assertEquals(
      "A.kt:15:1: error: expected f has no actual declaration in module <commonMain> for Native",
      IosResidentCompile.firstCompilerError(
        "warning: something\nA.kt:15:1: error: expected f has no actual declaration in module <commonMain> for Native\n" +
          "expect fun f()\n^^^^^^\nB.kt:2:1: error: a second one\n",
      ),
    )
    assertEquals("e: file:///A.kt:1:1 Unresolved reference", IosResidentCompile.firstCompilerError("i: x\ne: file:///A.kt:1:1 Unresolved reference\n"))
    assertEquals("no error line: the last one", "exception: boom", IosResidentCompile.firstCompilerError("\nexception: boom\n\n"))
    assertEquals("no output", IosResidentCompile.firstCompilerError(""))
  }

  @Test fun `the unit step leaves its unit for the delta step, and never an earlier one`() {
    val src = source("WarmKeep.kt", "package p\n\n@Composable\nfun K() {}\n")
    val (klib, sidecars) = warmUpInstall(listOf(src))
    val scratch = tmp.newFolder()
    val dir = File(scratch, IosResidentCompile.WARM_UP_DIR)
    val ok: (File, List<String>, (String) -> Unit) -> ToolResult? = { _, _, _ -> ToolResult(0, "") }
    // An earlier invocation's hand-over, then a warm-up that cannot run: the earlier one is gone all the same.
    File(dir, IosResidentCompile.WARM_UP_UNIT_RECORD).apply {
      parentFile.mkdirs()
      writeText("/stale/Old.kt\n/stale/unit-klib\n")
    }
    assertTrue(IosResidentCompile.warmUp(null, null, scratch, keepUnit = true) {} is IosResidentCompile.WarmUp.Skipped)
    assertFalse(dir.exists())

    assertTrue(IosResidentCompile.warmUp(klib, sidecars, scratch, ok, keepUnit = true) {} is IosResidentCompile.WarmUp.Warmed)
    assertEquals(
      "the source, then the planner's unit klib (no -nopack in this argv: <-o>.klib)",
      listOf(src.path, File(dir, "unit-klib.klib").path),
      File(dir, IosResidentCompile.WARM_UP_UNIT_RECORD).readLines(),
    )
    IosResidentCompile.warmUp(klib, sidecars, scratch, ok) {}
    assertFalse("without keepUnit the tree goes", dir.exists())
  }

  @Test fun `the delta step caches the unit's source into a reload of its own, on the worker, and clears its tree`() {
    val src = source("WarmDelta.kt", "package p\n\n@Composable\nfun D() {}\n")
    val (klib, sidecars) = warmUpInstall(listOf(src))
    File(klib, "default").mkdirs()
    File(klib, "default/manifest").writeText("unique_name=app\ndepends=\n")
    File(sidecars, IosDynamicCacheDriver.INSTALLED_CLOSURE_NAME).writeText(klib.path + "\n")
    val scratch = tmp.newFolder()
    val unit = handOver(scratch, src)
    val root = tmp.newFolder("cache-root")
    val saveDelta = File(root, "${IosDynamicCacheLayout.RELOAD_DIR}/a-save's-delta").apply {
      parentFile.mkdirs()
      writeText("kept")
    }
    var argv: List<String> = emptyList()
    val built = IosResidentCompile.warmUpDelta(klib, sidecars, scratch, residentDriver(root), { _, a, _ ->
      argv = a
      ToolResult(0, "")
    }) {}
    assertTrue("$built", built is IosResidentCompile.DeltaWarmUp.Built)
    val view = File(scratch, "${IosResidentCompile.WARM_UP_DIR}/reload")
    assertEquals(
      "its own reload first, then the real app and deps",
      listOf(view, File(root, "app"), File(root, "deps")).map { "-Xcache-directory=${it.path}" },
      argv.filter { it.startsWith("-Xcache-directory=") },
    )
    assertTrue(argv.contains("-Xadd-cache=${unit.path}"))
    assertTrue(argv.contains("-Xmake-per-file-cache"))
    assertTrue(argv.contains("-Xfile-to-cache=${src.path}"))
    assertTrue("a save's delta is left as it was", saveDelta.readText() == "kept")
    assertFalse("its own tree is cleared", File(scratch, IosResidentCompile.WARM_UP_DIR).exists())
  }

  @Test fun `the delta step skips by name, and clears its tree whatever happened`() {
    val src = source("WarmSkip.kt", "package p\n\n@Composable\nfun S() {}\n")
    val (klib, sidecars) = warmUpInstall(listOf(src))
    File(klib, "default").mkdirs()
    File(klib, "default/manifest").writeText("unique_name=app\ndepends=\n")
    File(sidecars, IosDynamicCacheDriver.INSTALLED_CLOSURE_NAME).writeText(klib.path + "\n")
    val root = tmp.newFolder("skip-root")
    fun warm(scratch: File, compile: (File, List<String>, (String) -> Unit) -> ToolResult?) =
      IosResidentCompile.warmUpDelta(klib, sidecars, scratch, residentDriver(root), compile) {}
    val never: (File, List<String>, (String) -> Unit) -> ToolResult? = { _, _, _ -> error("no compile expected") }

    val noHandOver = tmp.newFolder()
    assertEquals(IosResidentCompile.DeltaWarmUp.Skipped("the unit step left no unit to build a delta from"), warm(noHandOver, never))

    val noWorker = tmp.newFolder().also { handOver(it, src) }
    assertEquals(IosResidentCompile.DeltaWarmUp.Skipped("the warm konan worker is not available"), warm(noWorker) { _, _, _ -> null })
    assertFalse(File(noWorker, IosResidentCompile.WARM_UP_DIR).exists())

    val failed = tmp.newFolder().also { handOver(it, src) }
    assertEquals(
      IosResidentCompile.DeltaWarmUp.Skipped("the per-file cache did not build (exit 1): X.kt:1:1: error: nope"),
      warm(failed) { _, _, _ -> ToolResult(1, "X.kt:1:1: error: nope\n^\n") },
    )
    assertFalse(File(failed, IosResidentCompile.WARM_UP_DIR).exists())

    val refused = tmp.newFolder().also { handOver(it, src) }
    val refusal = IosResidentCompile.warmUpDelta(klib, sidecars, refused, { _, _, _, _ -> throw IosDynamicCacheUnavailable("no closure") }, never) {}
    assertEquals(IosResidentCompile.DeltaWarmUp.Skipped("IosDynamicCacheUnavailable: no closure"), refusal)
    assertFalse(File(refused, IosResidentCompile.WARM_UP_DIR).exists())
  }

  @Test fun `the IDE's warm-up task runs the unit step first, as a task of its own`() {
    val project = org.gradle.testfixtures.ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    InterpreterCompilerGradlePlugin.registerIosResidentWarmup(project, "iosSimulatorArm64")
    InterpreterCompilerGradlePlugin.registerIosResidentWarmup(project, "iosSimulatorArm64")
    val warmup = project.tasks.getByName("hotswanIosResidentWarmupIosSimulatorArm64")
    val unitStep = project.tasks.getByName("hotswanIosResidentWarmupUnitIosSimulatorArm64")
    assertTrue(warmup is HotSwanIosResidentWarmupTask && unitStep is HotSwanIosResidentWarmupUnitTask)
    assertEquals(setOf(unitStep), warmup.taskDependencies.getDependencies(warmup))
    assertEquals(emptySet<Any>(), unitStep.taskDependencies.getDependencies(unitStep))
  }

  /** What the unit step leaves: a unit klib (a directory, as `-nopack` makes it) and the record naming it. */
  private fun handOver(scratch: File, src: File): File {
    val dir = File(scratch, IosResidentCompile.WARM_UP_DIR)
    val unit = File(dir, "unit-klib").apply { mkdirs() }
    File(unit, "default").mkdirs()
    File(unit, "default/manifest").writeText("unique_name=app\$hsunit\ndepends=app\n")
    File(dir, IosResidentCompile.WARM_UP_UNIT_RECORD).writeText("${src.path}\n${unit.path}\n")
    return unit
  }

  /** The driver a resident delta builds with, on [root]'s real layout and the warm-up's own reload. */
  private fun residentDriver(root: File): (File, Set<File>, File, File) -> IosDynamicCacheDriver = { unit, klibs, konanHome, view ->
    IosDynamicCacheDriver(
      layout = IosDynamicCacheLayout(root, reloadView = view),
      closure = IosKlibClosure.resolve(libraries = klibs.toList(), roots = listOf(unit)),
      konanHome = konanHome,
      target = "ios_simulator_arm64",
      appKlib = unit,
      appUniqueName = "app\$hsunit",
      stubFrameworkDir = null,
      archiveExtractRoot = File(view.parentFile, "included"),
      backendThreads = null,
      log = {},
    )
  }

  /** An installed build whose recorded compile is [sources], with the argv the unit planner accepts. */
  private fun warmUpInstall(sources: List<File>): Pair<File, File> {
    val home = tmp.newFolder()
    val klib = File(home, "shared").apply { mkdirs() }
    val sidecars = File(home, IosDynamicCacheDriver.INSTALLED_SIDECARS_DIR).apply { mkdirs() }
    val argv = listOf(
      "-module-name", "app", "-library", "/konan/klib/common/stdlib",
      "-P", "plugin:${InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID}:enabled=true",
      "-Xfragment-sources=" + sources.joinToString(",") { "commonMain:${it.path}" },
    ) + sources.map { it.path }
    File(sidecars, "resident-argv.txt").writeText(IosResidentArgv.encode(argv))
    return klib to sidecars
  }

  @Test fun `the warm-up compiles in a scratch tree of its own and never touches a save's`() {
    assertTrue(IosResidentCompile.warmUp(null, null, tmp.newFolder()) {} is IosResidentCompile.WarmUp.Skipped)
    val src = source("WarmUnit.kt", "package p\n\n@Composable\nfun U() {}\n")
    val home = tmp.newFolder("warm-installed")
    val klib = File(home, "shared").apply { mkdirs() }
    val sidecars = File(home, IosDynamicCacheDriver.INSTALLED_SIDECARS_DIR).apply { mkdirs() }
    // A compile the planner accepts: a module name, the fragment map, and HotSwan's compiler plugin.
    val argv = listOf(
      "-module-name",
      "app",
      "-library",
      "/konan/klib/common/stdlib",
      "-P",
      "plugin:${InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID}:enabled=true",
      "-Xfragment-sources=commonMain:${src.path}",
      src.path,
    )
    File(sidecars, "resident-argv.txt").writeText(IosResidentArgv.encode(argv))
    val scratch = tmp.newFolder("warm-scratch")
    val unit = File(scratch, "unit-klib/keep").apply {
      parentFile.mkdirs()
      writeText("a save's unit")
    }
    val unitSidecars = File(scratch, "sidecars/keep").apply {
      parentFile.mkdirs()
      writeText("a save's sidecars")
    }
    File(scratch, "${IosResidentCompile.WARM_UP_DIR}/unit-klib/stale").apply {
      parentFile.mkdirs()
      writeText("an earlier warm-up")
    }
    val prior = System.getProperty("hotswan.iosKonanWorker")
    System.setProperty("hotswan.iosKonanWorker", "false")
    try {
      assertEquals(
        "planned all the way to the worker, which is off here",
        IosResidentCompile.WarmUp.Skipped("the warm konan worker is not available"),
        IosResidentCompile.warmUp(klib, sidecars, scratch) {},
      )
    } finally {
      if (prior == null) System.clearProperty("hotswan.iosKonanWorker") else System.setProperty("hotswan.iosKonanWorker", prior)
    }
    assertTrue("a save's unit is left as it was", unit.isFile && unit.readText() == "a save's unit")
    assertTrue("and its sidecars", unitSidecars.isFile)
    assertFalse("its own tree, an earlier warm-up's included, is cleared", File(scratch, IosResidentCompile.WARM_UP_DIR).exists())
  }

  @Test fun `a unit is handed the installed frozen table, and a snapshot with keys but no table is refused`() {
    val none = tmp.newFolder("no-literals")
    assertEquals("no literal patching, nothing to freeze", emptyList<String>(), IosResidentCompile.frozenTableOptions(none))
    val predates = tmp.newFolder("predates").apply { File(this, "literal-keys").mkdirs() }
    assertEquals("keys and no table: it predates the table", null, IosResidentCompile.frozenTableOptions(predates))
    val kept = tmp.newFolder("kept").apply {
      File(this, "literal-keys").mkdirs()
      File(this, IosDynamicCacheDriver.LITERAL_FROZEN_NAME).writeText("# HotSwan v2 literal frozen table\nversion: 1\ncount: 0\n")
    }
    assertEquals(
      listOf(
        "-P",
        "plugin:${InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID}:literalFrozenFrom=${File(kept, IosDynamicCacheDriver.LITERAL_FROZEN_NAME).path}",
      ),
      IosResidentCompile.frozenTableOptions(kept),
    )
    assertTrue("the snapshot keeps it", IosDynamicCacheDriver.LITERAL_FROZEN_NAME in IosDynamicCacheDriver.INSTALLED_SIDECAR_NAMES)
  }

  @Test fun `no snapshot of the installed build is refused by name`() {
    assertTrue(refusal(compile(null, null, emptyList())).contains("build the app once from Xcode"))
  }

  @Test fun `an installed build that promoted nothing refuses, because the unit would promote`() {
    val a = source("A.kt", "A")
    val (klib, sidecars) = snapshot(listOf(a), promotion = """{"schemaVersion": 1, "refused": true, "collision": "x"}""")
    assertTrue(refusal(compile(klib, sidecars, listOf(a.path))).contains("promoted no file-local"))
  }

  @Test fun `an installed build that promoted but kept no record of it is refused`() {
    val a = source("A.kt", "A")
    val (klib, sidecars) = snapshot(listOf(a), promotion = null)
    assertTrue(refusal(compile(klib, sidecars, listOf(a.path))).contains("kept no record"))
  }

  @Test fun `a source the installed build did not compile is refused, and so is one it compiled that is gone`() {
    val a = source("A.kt", "A")
    val b = source("B.kt", "B")
    val (klib, sidecars) = snapshot(listOf(a))
    assertTrue(refusal(compile(klib, sidecars, listOf(a.path, b.path))).contains("B.kt is new"))
    assertTrue(refusal(compile(klib, sidecars, emptyList())).contains("A.kt is gone"))
    assertTrue(refusal(compile(klib, sidecars, null)).contains("unknown"))
  }

  @Test fun `a library the installed build compiled against that moved in place is refused, and so are missing stamps`() {
    val a = source("A.kt", "A")
    val lib = tmp.newFolder("ui-components").apply {
      File(this, "default").mkdirs()
      File(this, "default/manifest").writeText("v1")
    }
    val (klib, sidecars) = snapshot(listOf(a), libraries = listOf(lib))
    a.writeText("A2")
    File(lib, "default/manifest").writeText("v2, the module recompiled")
    assertTrue(refusal(compile(klib, sidecars, listOf(a.path))).contains("ui-components changed since the build the app runs"))
    assertTrue("marked, so the next app-cache run retakes the snapshot", File(sidecars, IosDynamicCacheDriver.INSTALLED_STALE_NAME).isFile)
    File(sidecars, IosResidentInputs.FILE_NAME).delete()
    assertTrue(refusal(compile(klib, sidecars, listOf(a.path))).contains("kept no stamps"))
    File(sidecars, IosDynamicCacheDriver.INSTALLED_CLOSURE_NAME).delete()
    assertTrue(refusal(compile(klib, sidecars, listOf(a.path))).contains("kept no klib closure"))
  }

  @Test fun `nothing changed since the installed build puts its sidecars back rather than compiling`() {
    val a = source("A.kt", "A")
    val (klib, sidecars) = snapshot(listOf(a))
    val live = tmp.newFolder("live-revert").apply { File(this, "op-stream-manifest.json").writeText("the merged manifest of an edit") }
    var preBuildSnapshots = 0
    val outcome = IosResidentCompile.compile(klib, sidecars, listOf(a.path), tmp.newFolder(), live, beforeMerge = { preBuildSnapshots++ }) {}
    assertTrue("$outcome", outcome is IosResidentCompile.Outcome.Reverted)
    val installed = File(sidecars, "op-stream-manifest.json").readText()
    assertEquals(installed, File(live, "op-stream-manifest.json").readText())
    assertEquals("the promotion set too", File(sidecars, "op-stream-promotion-set.json").readText(), File(live, "op-stream-promotion-set.json").readText())
    assertEquals(parseManifestStamp(installed)!!.token, (outcome as IosResidentCompile.Outcome.Reverted).manifestToken)
    assertEquals("the pre-build snapshot is taken first, as before a merge", 1, preBuildSnapshots)
    assertFalse("nothing was compiled", File(tmp.root, "unit-klib").exists())
    // The A/B arm (kill switch off): the module compile takes it.
    System.setProperty("hotswan.test.iosResidentRevert", "false")
    try {
      assertTrue(refusal(compile(klib, sidecars, listOf(a.path))).contains("no source file differs"))
    } finally {
      System.clearProperty("hotswan.test.iosResidentRevert")
    }
  }

  @Test fun `a declaration the delta would carry that the unit no longer declares is named`() {
    fun row(key: String) = ManifestText.Row(key, "/m/A.kt", "{\"key\": \"$key\", \"source\": \"/m/A.kt\"}")
    val unit = ManifestText.render(4, ManifestStamp("t", "app", "ok", emptyList()), emptyList(), listOf(row("p.A()"), row("p.B(kotlin.Int)")))
    assertEquals("B's signature changed", listOf("p.B()"), IosResidentCompile.undeclared(listOf("p.A()", "p.B()"), unit))
    assertEquals(emptyList<String>(), IosResidentCompile.undeclared(listOf("p.A()", "p.B(kotlin.Int)"), unit))
    assertEquals(null, IosResidentCompile.undeclared(listOf("p.A()"), null))
    assertEquals(null, IosResidentCompile.undeclared(listOf("p.A()"), "{not json"))
  }

  @Test fun `a refused promotion is read from the field, not from any mention of the word`() {
    assertTrue(IosResidentCompile.promotionRefused("""{"schemaVersion": 1, "refused": true}"""))
    assertFalse(IosResidentCompile.promotionRefused("""{"schemaVersion": 1, "refused": false, "promoted": ["refused"]}"""))
  }

  @Test fun `a changed file whose delta derives nothing is refused in the derivation's own words`() {
    val a = source("A.kt", "A")
    val (klib, sidecars) = snapshot(listOf(a))
    a.writeText("A2")
    // The installed build adapted nothing (no subjects kept): the derivation's own sentence, and the Gradle path.
    assertTrue(refusal(compile(klib, sidecars, listOf(a.path))).contains("adapts no reloadable declaration"))
  }

  @Test fun `what the delta carries differs from the INSTALLED build, whatever an older session left`() {
    // X changed in the last session and is in the installed build; this save edits Y. A session base from
    // before that install names X as well, which no file of the unit declares; the snapshot does not.
    val x = source("X.kt", "package p\n\n@Composable\nfun XComp() { Text(\"new\") }\n")
    val y = source("Y.kt", "package p\n\n@Composable\nfun YComp() { Text(\"a\") }\n")
    val (_, sidecars) = snapshot(listOf(x, y))
    val installed = manifest(x.path to x.readText(), y.path to y.readText()).replace(
      "]}}",
      "]}, \"composables\": [], \"reloadableDecls\": [{\"key\": \"p.XComp()\", \"fp\": \"f\", \"covered\": true, \"source\": \"${x.path}\"}, " +
        "{\"key\": \"p.YComp()\", \"fp\": \"g\", \"covered\": true, \"source\": \"${y.path}\"}]}",
    )
    y.writeText("package p\n\n@Composable\nfun YComp() { Text(\"b\") }\n")
    val delta = IosResidentCompile.deltaFor(installed, listOf("p.XComp()", "p.YComp()")) { File(it).takeIf(File::isFile)?.readText() }
    assertEquals(null, delta.refusal)
    assertEquals(listOf("p.YComp()"), delta.decls)
    assertEquals(emptyList<String>(), delta.absent)
    File(sidecars, "op-stream-manifest.json").writeText(installed)
  }

  @Test fun `a record ties to the manifest its merge wrote, and a later compile unties it`() {
    val live = File(tmp.newFolder(), "op-stream-manifest.json")
    val record = IosResidentRecord.Compiled("/u", "/k", "/s", listOf("p.A()"), emptyList(), listOf("/m/A.kt"), 1, manifestToken = "t1")
    assertTrue(iosResidentRecordRefusal(record.manifestToken, live)!!.contains("no stamped manifest"))
    live.writeText("{\"schemaVersion\": 4, \"build\": {\"token\": \"t1\", \"module\": \"m\", \"status\": \"ok\", \"sources\": []}}")
    assertEquals(null, iosResidentRecordRefusal(record.manifestToken, live))
    live.writeText("{\"schemaVersion\": 4, \"build\": {\"token\": \"t2\", \"module\": \"m\", \"status\": \"ok\", \"sources\": []}}")
    assertTrue(iosResidentRecordRefusal(record.manifestToken, live)!!.contains("written again after the resident compile"))
  }

  @Test fun `the record reads back what was written, and a partial one reads as absent`() {
    val file = File(tmp.newFolder(), IosResidentRecord.FILE_NAME)
    val compiled = IosResidentRecord.Compiled("/u", "/k", "/s", listOf("p.A()", "p.B(kotlin.Int)"), listOf("p.c"), listOf("/m/A.kt"), 812, "tok")
    IosResidentRecord.write(file, compiled)
    assertEquals(compiled, IosResidentRecord.read(file))
    IosResidentRecord.write(file, IosResidentRecord.Refused("because \"quoted\""))
    assertEquals(IosResidentRecord.Refused("because \"quoted\""), IosResidentRecord.read(file))
    IosResidentRecord.write(file, IosResidentRecord.Reverted("tok"))
    assertEquals(IosResidentRecord.Reverted("tok"), IosResidentRecord.read(file))
    file.writeText("{\"status\": \"reverted\"}")
    assertEquals("a revert with no token ties to nothing", null, IosResidentRecord.read(file))
    file.writeText("{\"status\": \"compiled\", \"unitKlib\": \"/u\"}")
    assertEquals(null, IosResidentRecord.read(file))
  }

  @Test fun `every file declaring a name the delta must define is compiled too`() {
    fun row(key: String, source: String) = ManifestText.Row(key, source, "{}")
    val rows = listOf(row("p.X", "/m/A.kt"), row("p.Y()", "/m/B.kt"), row("p.Z", "/m/C.kt"), row("p.X", "/gen/G.kt"))
    val recorded = setOf("/m/A.kt", "/m/B.kt", "/m/C.kt", "/m/K.kt")
    assertEquals(
      "the dirty file, the literal-key refresh, then A for X; G declares X too but the installed build did not compile it",
      listOf("/m/B.kt", "/m/K.kt", "/m/A.kt"),
      IosResidentCompile.unitFiles(listOf("/m/B.kt"), listOf("/m/K.kt"), listOf("p.X"), rows, recorded),
    )
    assertEquals(listOf("/m/B.kt"), IosResidentCompile.unitFiles(listOf("/m/B.kt"), emptyList(), emptyList(), rows, recorded))
  }

  @Test fun `a name the delta must define is never left to a file the unit cannot compile`() {
    // A declares X; B's edit declares X too, so the delta must define X and the compiler matches it by name in both.
    val a = source("A.kt", "package p\n\nprivate val X = 1\n")
    val b = source("B.kt", "package p\n\n@Composable\nfun Y() {}\n")
    val (klib, sidecars) = snapshot(listOf(a, b))
    fun manifestWith(extraRows: String) = manifest(a.path to a.readText(), b.path to b.readText()).replace(
      "]}}",
      "]}, \"composables\": [], \"reloadableDecls\": [{\"key\": \"p.X\", \"fp\": \"f\", \"covered\": false, \"source\": \"${a.path}\"}, " +
        "{\"key\": \"p.Y()\", \"fp\": \"g\", \"covered\": true, \"source\": \"${b.path}\"}$extraRows]}",
    )
    // Both taken before the edit: a manifest's stamp hashes the sources as they are when it is rendered.
    val base = manifestWith("")
    val withGenerated = manifestWith(", {\"key\": \"p.X\", \"fp\": \"h\", \"covered\": false, \"source\": \"/generated/G.kt\"}")
    File(sidecars, "op-stream-manifest.json").writeText(base)
    b.writeText("package p\n\nprivate val X = 2\n\n@Composable\nfun Y() { X }\n")
    File(sidecars, "op-stream-adapter-subjects.json").writeText("[\"p.Y()\"]")
    // The snapshot's own manifest (written above per case) and subjects are the delta's base.
    fun resident() = refusal(
      IosResidentCompile.compile(klib, sidecars, listOf(a.path, b.path), tmp.newFolder(), tmp.newFolder()) {},
    )
    // A is compiled with B, so whatever stops this save here, it is not X.
    val withA = resident()
    assertFalse(withA, withA.contains("which the installed build did not compile"))
    // A file outside the installed build's compile declares X too: the unit cannot compile it, so the save is refused.
    File(sidecars, "op-stream-manifest.json").writeText(withGenerated)
    val outside = resident()
    assertTrue(outside, outside.contains("p.X is also declared in G.kt, which the installed build did not compile"))
    // Every file declaring X recompiled: what each promotes is the unit's to say, so whatever stops this save, not that.
    File(sidecars, "op-stream-manifest.json").writeText(base)
    a.writeText("package p\n\nprivate val X = 3\n")
    val fresh = resident()
    assertFalse(fresh, fresh.contains("which the installed build did not compile"))
  }
}
