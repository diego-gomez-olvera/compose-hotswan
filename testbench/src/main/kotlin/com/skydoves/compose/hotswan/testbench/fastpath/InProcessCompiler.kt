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
package com.skydoves.compose.hotswan.testbench.fastpath

import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.PrintStream

/**
 * A real in-process K2/JVM compile with the real Compose and HotSwan plugins in production order
 * (`-Xcompiler-plugin-order=androidx.compose.compiler.plugins.kotlin>com.github.skydoves.compose.hotswan.compiler`, as
 * `InterpreterCompilerGradlePlugin` emits; otherwise `$composer`-keyed predicates read false). Unlike
 * `:interpreter-compiler`'s test-only `RealComposeK2Compiler`, compile errors are ordinary results and their paths are
 * rewritten back to the original fixture files.
 */
public object InProcessCompiler {

  /** The Compose compiler plugin's id: the left-hand side of the pipeline-order edge. */
  public const val COMPOSE_PLUGIN_ID: String = "androidx.compose.compiler.plugins.kotlin"

  /** The HotSwan compiler plugin's id (see `InterpreterCompilerScaffold`). */
  public const val HOTSWAN_PLUGIN_ID: String = "com.github.skydoves.compose.hotswan.compiler"

  private const val COMPOSE_PLUGIN_CP_PROPERTY = "hotswan.testbench.composePluginClasspath"
  private const val HOTSWAN_PLUGIN_CP_PROPERTY = "hotswan.testbench.hotswanPluginClasspath"

  /**
   * One compile. Sources are staged into `<workDir>/src` and classes go to `<workDir>/build/classes`; both names matter,
   * because the plugin anchors its subject manifest on them. [sources] are contents read once per cycle; [origins] maps
   * staged names to the paths diagnostics should show. `@Synchronized` because `System.out` is swapped around the
   * compile, and interleaved compiles would silence stdout for good.
   */
  @Synchronized
  public fun compile(
    workDir: File,
    moduleName: String,
    sources: Map<String, String>,
    hotswanPluginOptions: List<String> = emptyList(),
    extraClasspath: List<File> = emptyList(),
    jvmTarget: String = "11",
    origins: Map<String, String> = emptyMap(),
    echoPluginLog: Boolean = false,
  ): CompileResult {
    // Emptied, not just created: a stale source would be compiled again, and stale classes or a stale
    // `op-stream-adapter-subjects.json` would let a refused delta install the previous save's bodies (the delta entry's
    // name is deterministic). Callers also use a fresh `workDir` per compile.
    val srcDir = File(workDir, "src")
    val outDir = File(workDir, "build/classes")
    File(workDir, "build").deleteRecursively()
    srcDir.deleteRecursively()
    srcDir.mkdirs()
    outDir.mkdirs()
    sources.forEach { (name, text) -> File(srcDir, name).apply { parentFile.mkdirs() }.writeText(text) }

    val messages = mutableListOf<String>()
    // `severity.isError` covers `EXCEPTION` too, which is how a plugin crash during IR generation is reported.
    val errorMessages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = errorMessages.isNotEmpty()
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        val where = location?.let { " (${it.path}:${it.line}:${it.column})" } ?: ""
        val line = "${severity.name}: $message$where"
        messages += line
        if (severity.isError) errorMessages += line
      }
    }

    val args = K2JVMCompilerArguments().apply {
      freeArgs = listOf(srcDir.absolutePath)
      destination = outDir.absolutePath
      classpath = (hostClasspath() + extraClasspath).joinToString(File.pathSeparator) { it.absolutePath }
      noStdlib = true
      noReflect = true
      this.moduleName = moduleName
      jdkHome = System.getProperty("java.home")
      this.jvmTarget = jvmTarget
      pluginClasspaths = (composePluginJars() + hotswanPluginJars()).map { it.absolutePath }.toTypedArray()
      pluginOptions = hotswanPluginOptions
        .map { "plugin:$HOTSWAN_PLUGIN_ID:$it" }.toTypedArray()
      // The pipeline edge (see the class KDoc); without it the two IR extensions run in ServiceLoader order, which
      // depends on classpath order.
      pluginOrderConstraints = arrayOf("$COMPOSE_PLUGIN_ID>$HOTSWAN_PLUGIN_ID")
    }

    // Some plugin diagnostics are printlns, so stdout is captured (echoed only on request) into `pluginLog`.
    val realOut = System.out
    val captured = ByteArrayOutputStream()
    val exit = try {
      System.setOut(
        if (echoPluginLog) {
          PrintStream(TeeOutputStream(realOut, captured), true)
        } else {
          PrintStream(captured, true)
        },
      )
      K2JVMCompiler().exec(collector, Services.EMPTY, args)
    } finally {
      System.out.flush()
      System.setOut(realOut)
    }

    val rewrite = { line: String ->
      origins.entries.fold(line) { acc, (staged, origin) ->
        acc.replace(File(srcDir, staged).absolutePath, origin)
      }
    }
    return CompileResult(
      exitOk = exit.code == 0,
      messages = messages.map(rewrite),
      errors = errorMessages.map(rewrite),
      pluginLog = captured.toString(Charsets.UTF_8).lines().filter { it.isNotBlank() } + messages.map(rewrite),
      classesDir = outDir,
      moduleBuildDir = File(workDir, "build"),
    )
  }

  /** The classpath this process runs on, including `androidx.compose.runtime` and `:testbench` itself. */
  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty().split(File.pathSeparator)
      .filter { it.isNotBlank() }.map { File(it) }.filter { it.exists() }

  private fun composePluginJars(): List<File> = requiredClasspathProperty(COMPOSE_PLUGIN_CP_PROPERTY)

  private fun hotswanPluginJars(): List<File> = requiredClasspathProperty(HOTSWAN_PLUGIN_CP_PROPERTY)

  private fun requiredClasspathProperty(name: String): List<File> {
    val raw = System.getProperty(name)
    check(!raw.isNullOrBlank()) {
      "-D$name was not set. The in-process fast path needs it; see the `realComposeCompilerPlugin` / " +
        "`hotswanCompilerPlugin` configurations in testbench/build.gradle.kts. Run this through Gradle " +
        "(`:testbench:test` or `:testbench:watch`), not from a bare JVM."
    }
    val files = raw.split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it) }
    val missing = files.filterNot { it.exists() }
    check(missing.isEmpty()) { "-D$name references missing files: $missing" }
    return files
  }

  private class TeeOutputStream(private val a: OutputStream, private val b: OutputStream) : OutputStream() {
    override fun write(byte: Int) {
      a.write(byte)
      b.write(byte)
    }

    override fun write(buf: ByteArray, off: Int, len: Int) {
      a.write(buf, off, len)
      b.write(buf, off, len)
    }

    override fun flush() {
      a.flush()
      b.flush()
    }
  }
}

/** One compile's outcome. A failed compile is an ordinary value here, not an exception. */
public class CompileResult(
  public val exitOk: Boolean,
  public val messages: List<String>,
  /** Every diagnostic at an error severity: `ERROR` and `EXCEPTION`. See the collector's comment. */
  public val errors: List<String>,
  public val pluginLog: List<String>,
  public val classesDir: File,
  /** `<workDir>/build`: the root the plugin's sidecar writers anchor under. */
  public val moduleBuildDir: File,
) {

  public val ok: Boolean get() = exitOk && errors.isEmpty()

  public fun emittedClassInternalNames(): List<String> =
    classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }
      .map { it.relativeTo(classesDir).path.removeSuffix(".class").replace(File.separatorChar, '/') }
      .sorted().toList()

  /** The keys in `op-stream-adapter-subjects.json`, the same sidecar the iOS driver reads to decide what a delta carries. */
  public fun adapterSubjectKeys(): List<String> {
    val f = File(moduleBuildDir, "generated/hotswan-v2/op-stream-adapter-subjects.json")
    if (!f.isFile) return emptyList()
    // A bare top-level JSON array of strings, the schema `AdapterSubjectsManifestWriter` documents.
    return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(f.readText())
      .map { it.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\") }
      .toList()
  }
}
