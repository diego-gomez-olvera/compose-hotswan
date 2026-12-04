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
import org.junit.Test
import java.io.File

/**
 * The unit compile's command line. Each rule is one konanc or the runtime would otherwise enforce later: a same-named
 * unit is a cyclic dependency, a unit told about fragment members it was not given does not compile, and a unit
 * compiled anywhere but the real paths imports promoted names the running image does not export (so its sidecars
 * are redirected instead).
 */
class IosResidentUnitTest {

  private val pre = "com.github.skydoves.compose.hotswan.compiler.pre"
  private val main = "com.github.skydoves.compose.hotswan.compiler"
  private val a = "/m/src/commonMain/kotlin/A.kt"
  private val b = "/m/src/iosMain/kotlin/B.kt"
  private val c = "/m/src/commonMain/kotlin/C.kt"
  private val recorded = listOf(
    "-g",
    "-module-name", "App.app:shared",
    "-Xshort-module-name=shared",
    "-produce", "library",
    "-library", "/libs/stdlib",
    "-Xfragment-sources=commonMain:$a,commonMain:$c",
    "-Xfragment-sources=iosMain:$b",
    "-P", "plugin:$pre:emitOpStreamManifest=true",
    "-P", "plugin:$main:reloadAdapterBlanket=true",
    "-P", "plugin:$main:deltaInstallDecls=old",
    "-P", "plugin:androidx.compose.compiler.plugins.kotlin:sourceInformation=true,plugin:$main:deltaAbsentDecls=old",
    "-Xdump-perf=/tmp/perf.json",
    "-o", "/m/build/klib/shared",
    a, b, c,
  )
  private val installed = File("/cache/installed-klib/App.app_shared/shared")
  private val sidecars = File("/m/build/hotswan-resident/iosSimulatorArm64/sidecars")
  private val out = File("/m/build/hotswan-resident/iosSimulatorArm64/unit-klib")

  private fun plan(unit: List<String>, argv: List<String> = recorded, extra: List<String> = emptyList()) =
    IosResidentUnit.plan(argv, unit, installed, sidecars, out, extra)

  private fun compile(unit: List<String>, extra: List<String> = emptyList()): List<String> {
    val plan = plan(unit, extra = extra)
    assertTrue("expected a compile: $plan", plan is IosResidentUnit.Plan.Compile)
    return (plan as IosResidentUnit.Plan.Compile).argv
  }

  @Test fun `the unit is renamed, so it does not depend on itself`() {
    val argv = compile(listOf(a))
    assertEquals("App.app:shared\$hsunit", argv[argv.indexOf("-module-name") + 1])
    assertTrue(argv.contains("-Xshort-module-name=shared_hsunit"))
  }

  @Test fun `it compiles against the installed module klib, as a library and a friend`() {
    val argv = compile(listOf(a))
    val libraries = argv.indices.filter { argv[it] == "-library" }.map { argv[it + 1] }
    assertEquals(listOf("/libs/stdlib", installed.path), libraries)
    assertTrue(argv.contains("-friend-modules=${installed.path}"))
  }

  @Test fun `only the unit's files are compiled, at their real paths, each in its own fragment`() {
    val argv = compile(listOf(a, b))
    assertEquals(listOf(a, b), argv.filter { it.endsWith(".kt") && !it.startsWith("-") })
    assertEquals(
      listOf("-Xfragment-sources=commonMain:$a", "-Xfragment-sources=iosMain:$b"),
      argv.filter { it.startsWith("-Xfragment-sources=") },
    )
    assertFalse("a file outside the unit is not compiled", argv.any { it.contains(c) })
  }

  @Test fun `every HotSwan plugin the module ran writes its sidecars under the unit's directory`() {
    val argv = compile(listOf(a))
    val options = argv.filter { it.contains(":${IosResidentUnit.SIDECAR_BUILD_DIR_OPTION}=") }
    assertEquals(
      setOf("plugin:$pre:sidecarBuildDir=${sidecars.path}", "plugin:$main:sidecarBuildDir=${sidecars.path}"),
      options.toSet(),
    )
    assertEquals(2, options.size)
    options.forEach { assertEquals("each is its own -P", "-P", argv[argv.indexOf(it) - 1]) }
  }

  @Test fun `a plugin the module did not run is not given the option`() {
    val withoutPre = recorded.filterIndexed { i, it ->
      !it.startsWith("plugin:$pre:") && !(it == "-P" && recorded.getOrNull(i + 1)?.startsWith("plugin:$pre:") == true)
    }
    val argv = (plan(listOf(a), argv = withoutPre) as IosResidentUnit.Plan.Compile).argv
    assertFalse(argv.any { it.startsWith("plugin:$pre:") })
    assertTrue(argv.contains("plugin:$main:sidecarBuildDir=${sidecars.path}"))
  }

  @Test fun `the recorded output, perf dump, delta sets and sidecar dir are replaced by the unit's own`() {
    val stale = recorded.toMutableList().apply { addAll(0, listOf("-P", "plugin:$main:sidecarBuildDir=/stale")) }
    val mine = listOf("-P", "plugin:$main:deltaInstallDecls=new")
    val argv = (plan(listOf(a), argv = stale, extra = mine) as IosResidentUnit.Plan.Compile).argv
    assertEquals(out.path, argv[argv.indexOf("-o") + 1])
    assertEquals(1, argv.count { it == "-o" })
    assertFalse(argv.any { it.startsWith("-Xdump-perf") })
    assertEquals(listOf("plugin:$main:deltaInstallDecls=new"), argv.filter { it.contains("deltaInstallDecls") })
    assertFalse(argv.any { it.contains("deltaAbsentDecls") || it.contains("/stale") })
    assertTrue(
      "a joined -P keeps the other plugins' options",
      argv.contains("plugin:androidx.compose.compiler.plugins.kotlin:sourceInformation=true"),
    )
  }

  @Test fun `an existing friend list keeps its members and gains the installed klib, in either spelling`() {
    // KGP writes it as two tokens; konanc also takes `=`.
    for (spelling in listOf(listOf("-friend-modules", "/other/friend"), listOf("-friend-modules=/other/friend"))) {
      val withFriends = recorded.toMutableList().apply { addAll(0, spelling) }
      val argv = (plan(listOf(a), argv = withFriends) as IosResidentUnit.Plan.Compile).argv
      assertEquals(
        "$spelling",
        listOf("-friend-modules=/other/friend${File.pathSeparator}${installed.path}"),
        argv.filter { it.startsWith("-friend-modules") },
      )
      assertFalse("$spelling", argv.contains("/other/friend"))
    }
  }

  @Test fun `the unit klib is where konanc puts it, packed or not`() {
    assertEquals(File(out.path + ".klib"), (plan(listOf(a)) as IosResidentUnit.Plan.Compile).unitKlib)
    val unpacked = recorded.toMutableList().apply { add(0, "-nopack") }
    assertEquals(out, (plan(listOf(a), argv = unpacked) as IosResidentUnit.Plan.Compile).unitKlib)
  }

  @Test fun `a report destination is not replayed, or one file's report would replace the module's`() {
    val compose = "androidx.compose.compiler.plugins.kotlin"
    val reporting = recorded.toMutableList().apply {
      addAll(0, listOf("-P", "plugin:$compose:metricsDestination=/m/build/metrics,plugin:$compose:reportsDestination=/m/build/reports"))
    }
    val argv = (plan(listOf(a), argv = reporting) as IosResidentUnit.Plan.Compile).argv
    assertFalse(argv.any { it.contains("Destination=") })
    assertTrue(argv.contains("plugin:$compose:sourceInformation=true"))
  }

  @Test fun `a file the last compile did not have is refused, because its fragment is unknown`() {
    val plan = plan(listOf("/m/src/commonMain/kotlin/New.kt"))
    assertTrue("$plan", plan is IosResidentUnit.Plan.Refused && plan.reason.contains("New.kt"))
  }

  @Test fun `a file no fragment map places is refused`() {
    val unmapped = recorded.filterNot { it == "-Xfragment-sources=iosMain:$b" }
    val plan = plan(listOf(b), argv = unmapped)
    assertTrue("$plan", plan is IosResidentUnit.Plan.Refused && plan.reason.contains("places 0 of the 1"))
  }

  @Test fun `nothing to compile is not a compile`() {
    assertTrue(plan(emptyList()) is IosResidentUnit.Plan.Refused)
  }

  @Test fun `an argv without a module name is refused rather than compiled under the module's own name`() {
    val nameless = recorded.filterNot { it == "-module-name" || it == "App.app:shared" }
    assertTrue(plan(listOf(a), argv = nameless) is IosResidentUnit.Plan.Refused)
  }

  @Test fun `a compile that did not run HotSwan's compiler plugin is refused, since that plugin builds the delta`() {
    val bare = recorded.filterIndexed { i, it ->
      !it.startsWith("plugin:$main:") && !(it == "-P" && recorded.getOrNull(i + 1)?.startsWith("plugin:$main:") == true)
    }.map { it.replace(",plugin:$main:deltaAbsentDecls=old", "") }
    val plan = plan(listOf(a), argv = bare)
    assertTrue("$plan", plan is IosResidentUnit.Plan.Refused && plan.reason.contains("HotSwan's compiler plugin"))
  }

  @Test fun `a recorded installed-ids option is replaced by the unit's own`() {
    val stale = recorded.toMutableList().apply { addAll(0, listOf("-P", "plugin:$pre:installedIds=/stale/ids.txt")) }
    val mine = listOf("-P", "plugin:$pre:${IosResidentUnit.INSTALLED_IDS_OPTION}=/scratch/installed-ids.txt")
    val argv = (plan(listOf(a), argv = stale, extra = mine) as IosResidentUnit.Plan.Compile).argv
    assertEquals(listOf("plugin:$pre:installedIds=/scratch/installed-ids.txt"), argv.filter { "installedIds=" in it })
  }

  @Test fun `the unit hands the producer the installed ids, one per line, sorted`() {
    val root = kotlin.io.path.createTempDirectory("unit-ids").toFile()
    try {
      val sidecars = File(root, "sidecars").apply { mkdirs() }
      val scratch = File(root, "scratch")
      assertEquals("no registry kept: nothing to hand over", emptyList<String>(), IosResidentCompile.installedIdsOption(sidecars, scratch))
      File(sidecars, EXIT_REGISTRY_IDS_FILE_NAME).writeText("""{"exit": [5, -3], "fn": [9], "exitScoped2Content": [2]}""")
      val option = IosResidentCompile.installedIdsOption(sidecars, scratch)
      val file = File(scratch, IosResidentCompile.INSTALLED_IDS_NAME)
      assertEquals(listOf("-P", "plugin:${InterpreterCompilerGradlePlugin.PRE_COMPILER_PLUGIN_ID}:installedIds=${file.path}"), option)
      assertEquals("-3\n2\n5\n9\n", file.readText())
      File(sidecars, EXIT_REGISTRY_IDS_FILE_NAME).writeText("{}")
      assertEquals("an empty registry names nothing", emptyList<String>(), IosResidentCompile.installedIdsOption(sidecars, scratch))
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun `the installed-ids option is the one the pre plugin reads`() {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    val relative = "interpreter-compiler-pre/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/pre/" +
      "InterpreterPreCompilerCommandLineProcessor.kt"
    var cli: File? = null
    while (dir != null && cli == null) {
      cli = File(dir, relative).takeIf { it.isFile }
      dir = dir.parentFile
    }
    val text = (cli ?: throw AssertionError("$relative not found")).readText()
    assertTrue(text.contains("\"${IosResidentUnit.INSTALLED_IDS_OPTION}\" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_INSTALLED_IDS"))
  }
}
