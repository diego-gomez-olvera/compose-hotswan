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
package com.skydoves.compose.hotswan.testbench.parity

import com.skydoves.compose.hotswan.testbench.fastpath.CompileResult
import com.skydoves.compose.hotswan.testbench.fastpath.FixtureScaffold
import com.skydoves.compose.hotswan.testbench.fastpath.InProcessCompiler
import java.io.File
import java.util.Properties

/**
 * The Android parity leg's build-time half: a device cannot run kotlinc, so every shape is compiled here with
 * `InProcessCompiler` and dexed into `runtime.dex` (the shared parent), `base.dex` (fixture plus host), `delta.dex`
 * (the edit as a delta; absent when the plugin refused, which is the refusal) and `truth.dex` (a fresh image of the
 * edit, the oracle). Run through `:testbench:bakeParityFixtures`, which supplies the classpath properties plus
 * [D8_PROPERTY] and [ANDROID_JAR_PROPERTY].
 */
public object AndroidFixtureBaker {

  public const val D8_PROPERTY: String = "hotswan.testbench.d8"
  public const val ANDROID_JAR_PROPERTY: String = "hotswan.testbench.androidJar"

  /** The asset subdirectory the on-device leg reads. */
  public const val ASSET_ROOT: String = "parity"

  private const val PROBE_DIR_PREFIX = "probe-"

  @JvmStatic
  public fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "usage: AndroidFixtureBaker <outputDir>" }
    val out = File(args[0])
    val baked = bake(out)
    println("[parity] baked ${baked.size} shapes into ${out.absolutePath}")
  }

  /** Bake every corpus shape into `<out>/parity/<shapeId>/`. Returns the shape ids baked. */
  public fun bake(out: File, shapes: List<Shape> = ShapeCorpus.ALL): List<String> {
    val root = File(out, ASSET_ROOT)
    // Emptied first: a shape removed from the corpus must not keep answering from a stale asset, and a shape whose
    // delta became refusable must not keep shipping its previous entry.
    root.deleteRecursively()
    root.mkdirs()
    val work = File(out, "work").also {
      it.deleteRecursively()
      it.mkdirs()
    }
    val d8 = D8.locate()

    val runtime = InProcessCompiler.compile(
      workDir = File(work, "runtime"),
      moduleName = "parityruntime",
      sources = mapOf(FixtureScaffold.RUNTIME_FILE to FixtureScaffold.runtimeSource),
    )
    check(runtime.ok) { "the reload runtime did not compile:\n" + runtime.errors.joinToString("\n") }
    d8.dex(runtime.classesDir, File(root, "runtime.dex"), classpath = emptyList())

    File(root, "shapes.txt").writeText(shapes.joinToString("\n") { it.id } + "\n")

    for (shape in shapes) {
      val dir = File(root, shape.id).also { it.mkdirs() }
      val meta = Properties()
      meta["shape"] = shape.id
      meta["summary"] = shape.summary

      // The device cannot ask the server which phases the edit needs, so the host's answer is baked in.
      val phases = ProductPhaseProbe.probe(shape, File(work, PROBE_DIR_PREFIX + shape.id))
      meta[ProductPhaseProbe.KEY_REMEMBER_REINIT] = phases.rememberReinit.toString()
      meta[ProductPhaseProbe.KEY_STRUCTURAL_KEYS] = phases.structuralKeys.toString()
      meta[ProductPhaseProbe.KEY_BODY_CHANGED_KEYS] = phases.bodyChangedKeys.toString()
      meta[ProductPhaseProbe.KEY_PROBED] = phases.probed.toString()
      meta[ProductPhaseProbe.KEY_PROBE_FAILURE] = phases.failure

      val base = compileImage(work, shape.id, "base", shape.base, listOf("reloadAdapterBlanket=true"), runtime.classesDir, withHost = true)
      check(base.ok) { "shape `${shape.id}`: the BASE source did not compile:\n" + base.errors.joinToString("\n") }
      d8.dex(base.classesDir, File(dir, "base.dex"), classpath = listOf(runtime.classesDir))
      val subjects = base.adapterSubjectKeys()
      meta["package"] = packageOf(shape.base)
      meta["hostClass"] = packageOf(shape.base) + "." + FixtureScaffold.HOST_CLASS
      meta["requested"] = subjects.size.toString()

      val truth = compileImage(work, shape.id, "truth", shape.edited, listOf("reloadAdapterBlanket=true"), runtime.classesDir, withHost = true)
      check(truth.ok) { "shape `${shape.id}`: the EDITED source did not compile:\n" + truth.errors.joinToString("\n") }
      d8.dex(truth.classesDir, File(dir, "truth.dex"), classpath = listOf(runtime.classesDir))

      val delta = compileImage(
        work,
        shape.id,
        "delta",
        shape.edited,
        listOf("reloadAdapterBlanket=true", "deltaInstallDecls=" + subjects.joinToString(";")),
        runtime.classesDir,
        withHost = false,
      )
      check(delta.ok) { "shape `${shape.id}`: the DELTA did not compile:\n" + delta.errors.joinToString("\n") }
      meta["refusals"] = refusalsOf(delta).joinToString(" | ")
      val entry = delta.emittedClassInternalNames()
        .firstOrNull { it.startsWith("com/skydoves/compose/hotswan/reload/delta/") }
      if (entry == null) {
        meta["entryClass"] = ""
      } else {
        meta["entryClass"] = entry.replace('/', '.')
        d8.dex(delta.classesDir, File(dir, "delta.dex"), classpath = listOf(runtime.classesDir))
      }
      File(dir, "meta.properties").outputStream().use { meta.store(it, "hotswan parity fixture") }
    }
    return shapes.map { it.id }
  }

  private fun compileImage(
    work: File,
    shapeId: String,
    role: String,
    sources: Map<String, String>,
    options: List<String>,
    runtimeClasses: File,
    withHost: Boolean,
  ): CompileResult {
    val pkg = packageOf(sources)
    val all = if (withHost) {
      sources + (FixtureScaffold.HOST_FILE to FixtureScaffold.hostSource(pkg, "Root"))
    } else {
      sources
    }
    return InProcessCompiler.compile(
      // One directory per (shape, role), never reused, so no stale output can be picked up.
      workDir = File(work, "$shapeId-$role"),
      moduleName = "parity" + shapeId.replace("-", "") + role,
      sources = all,
      hotswanPluginOptions = options,
      extraClasspath = listOf(runtimeClasses),
    )
  }

  /** The plugin's own refusal lines, filtered exactly as `ReloadSession` filters them. */
  private fun refusalsOf(delta: CompileResult): List<String> = delta.pluginLog.filter {
    !it.startsWith("INFO:") &&
      ("reload delta" in it || "reload-delta option" in it || "hotswanInstallDeltaV1" in it)
  }

  private fun packageOf(sources: Map<String, String>): String = sources.values
    .mapNotNull { text ->
      text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("package ") }
        ?.removePrefix("package ")?.trim()
    }
    .distinct()
    .single()
}

/**
 * `d8` as a subprocess, so no R8 version has to be pinned and nothing new joins `java.class.path`, which is the fixture
 * compile classpath.
 */
internal class D8(private val d8: File, private val androidJar: File, private val libClasspath: List<File>) {

  fun dex(classesDir: File, outFile: File, classpath: List<File>) {
    val classFiles = classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }.toList()
    check(classFiles.isNotEmpty()) { "nothing to dex in ${classesDir.absolutePath}" }
    val outDir = File(outFile.parentFile, outFile.nameWithoutExtension + "-dexout")
    outDir.deleteRecursively()
    outDir.mkdirs()
    val cmd = ArrayList<String>()
    cmd += d8.absolutePath
    cmd += listOf("--min-api", "26", "--output", outDir.absolutePath, "--lib", androidJar.absolutePath)
    for (cp in libClasspath + classpath) cmd += listOf("--classpath", cp.absolutePath)
    classFiles.forEach { cmd += it.absolutePath }
    val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
    val log = p.inputStream.bufferedReader().readText()
    val code = p.waitFor()
    check(code == 0) { "d8 failed ($code) for ${classesDir.absolutePath}:\n$log" }
    val produced = outDir.listFiles()?.filter { it.extension == "dex" }.orEmpty()
    check(produced.size == 1) {
      "expected exactly one dex from ${classesDir.absolutePath}, got ${produced.map { it.name }} — a " +
        "multi-dex fixture would need the on-device loader to take an array, and silently loading only " +
        "the first is the kind of half-install that reports success"
    }
    produced.single().copyTo(outFile, overwrite = true)
    outDir.deleteRecursively()
  }

  companion object {
    fun locate(): D8 {
      val d8 = File(
        requireNotNull(System.getProperty(AndroidFixtureBaker.D8_PROPERTY)) {
          "-D${AndroidFixtureBaker.D8_PROPERTY} was not set; run this through :testbench-android:bakeParityFixtures"
        },
      )
      check(d8.canExecute()) { "d8 is not executable at ${d8.absolutePath}" }
      val jar = File(
        requireNotNull(System.getProperty(AndroidFixtureBaker.ANDROID_JAR_PROPERTY)) {
          "-D${AndroidFixtureBaker.ANDROID_JAR_PROPERTY} was not set"
        },
      )
      check(jar.isFile) { "android.jar not found at ${jar.absolutePath}" }
      // The library classpath is this process's classpath, the same one the fixture was compiled against.
      val lib = System.getProperty("java.class.path").orEmpty()
        .split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it) }.filter { it.exists() }
      return D8(d8, jar, lib)
    }
  }
}
