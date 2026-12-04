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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File

/**
 * Real Compose plugin harness for the pre vantage.
 *
 * Runs the shipped `:interpreter-compiler-pre` plugin together with the real
 * `androidx.compose.compiler.plugins.kotlin` plugin, in the production pipeline order for this module:
 *
 * ```
 * -Xcompiler-plugin-order=com.github.skydoves.compose.hotswan.compiler.pre>androidx.compose.compiler.plugins.kotlin
 * ```
 *
 * The pre-plugin runs before Compose's IR lowering, as `HotSwanCompilerGradlePlugin` wires it.
 *
 * ### Why the real plugin is required
 *
 * Compose contributes `androidx.compose.runtime.internal.ComposableFunction{N}` through
 * `ComposableFunctionTypeKindExtension`, a FIR extension: the frontend synthesizes the interface per arity
 * and, because the kind declares an `annotationOnInvokeClassId`, stamps its `invoke` with `@Composable`.
 * That class is not in the Compose runtime jar, so it cannot be put on a classpath, and a hand-written
 * `fun interface ComposableFunction0` stub cannot carry a working `@Composable`-annotated `invoke` while
 * still accepting lambda/SAM conversion.
 *
 * The pipeline-order flag does not affect that: the type kind is a frontend extension, so having the
 * Compose plugin on the plugin classpath makes `content: @Composable () -> Unit` resolve to
 * `ComposableFunction0<Unit>` at both vantages. The order flag still matters for the IR passes and is set
 * so the fixture matches production.
 *
 * ### The stub-shadowing hazard
 *
 * This module's test source set declares its own `androidx.compose.runtime.Composable` / `Composer` /
 * `ComposableFunction{N}` in `composestubs`. Those compile into `build/classes/kotlin/test`, which is on
 * the test JVM's classpath; leaked into a real-Compose compile they would shadow the genuine runtime and
 * collide with the compiler-synthesized `ComposableFunctionN`, silently turning every real-plugin test back
 * into a stub test. [hostClasspath] therefore excludes the test-classes root, and
 * `RealComposeContentInvokeBailTest` asserts the resulting bytecode really is Compose-lowered.
 */
internal object RealComposePreK2Compiler {

  const val COMPOSE_PLUGIN_ID: String = "androidx.compose.compiler.plugins.kotlin"

  private const val COMPOSE_PLUGIN_CP_PROPERTY = "hotswan.test.composePluginClasspath"
  private const val COMPOSE_RUNTIME_CP_PROPERTY = "hotswan.test.composeRuntimeClasspath"

  data class Result(
    val exitOk: Boolean,
    val messages: List<String>,
    val pluginLog: List<String>,
    val classesDir: File,
    /** `<workDir>/build`, where `OpStreamManifestWriter` anchors off the `src/` source path. */
    val moduleBuildDir: File,
  ) {
    val errors: List<String> get() = messages.filter { it.startsWith("ERROR") }

    fun bytesOf(internalName: String): ByteArray? =
      File(classesDir, "$internalName.class").takeIf { it.exists() }?.readBytes()

    /** The `op-stream-manifest.json` the pre-plugin emits under `emitOpStreamManifest=true`. */
    val opStreamManifest: File
      get() = File(moduleBuildDir, OpStreamManifestWriter.RELATIVE_PATH)

    /** The producer's exclusions sidecar beside the manifest: every uncovered composable with the reason it was declined. */
    val producerExclusions: File
      get() = File(opStreamManifest.parentFile, "op-stream-producer-exclusions.json")
  }

  fun compile(
    workDir: File,
    moduleName: String,
    sources: Map<String, String>,
    prePluginOptions: List<String> = emptyList(),
    /**
     * Options for the Compose plugin itself (`key=value`, e.g. `featureFlag=-StrongSkipping`). Empty by
     * default, so callers get the Compose compiler's own defaults, which is the right baseline for a
     * differential since that is what an app gets. Pass these to measure how a Compose feature flag moves
     * the lowering, i.e. to tell "the source shape costs N slots" apart from "this build configuration
     * costs N slots".
     */
    composePluginOptions: List<String> = emptyList(),
    // Kotlin's default JVM target is 1.8, which cannot inline bytecode from a JVM-11-compiled dependency, so a
    // fixture that calls an inline function from the Compose/stdlib jars on the host classpath fails with
    // "Cannot inline bytecode built with JVM target 11". Left null by default; a fixture that needs
    // `remember { … }` or any other inline callee passes it.
    jvmTargetOverride: String? = null,
    /**
     * Opt-in `-Xcontext-parameters`, for a fixture declaring `context(name: Type)` or a
     * `context(Type) () -> Unit` function type. Off by default.
     *
     * Context parameters are stable in Kotlin 2.4, so on this toolchain the flag does not change the
     * output. It is kept, and passed explicitly by `ProducerContextParameterContentTest`, so a fixture pins
     * the language configuration it means instead of inheriting the compiler's default, and so the 2.3.x
     * consumer line (which needs the flag) stays expressible from here.
     */
    contextParameters: Boolean = false,
    /** Compiled classes the sources compile against, as a library: what a resident save's installed klib is to it. */
    extraClasspath: List<File> = emptyList(),
  ): Result {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    sources.forEach { (name, text) -> File(srcDir, name).writeText(text.trimIndent()) }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val args = K2JVMCompilerArguments().apply {
      freeArgs = listOf(srcDir.absolutePath)
      destination = outDir.absolutePath
      classpath = (composeRuntimeJars() + extraClasspath + hostClasspath()).joinToString(File.pathSeparator) { it.absolutePath }
      noStdlib = true
      noReflect = true
      this.moduleName = moduleName
      jvmTargetOverride?.let { jvmTarget = it }
      if (contextParameters) this.contextParameters = true
      jdkHome = System.getProperty("java.home")
      pluginClasspaths = (composePluginJars() + prePluginRoots()).map { it.absolutePath }.toTypedArray()
      pluginOptions = (
        prePluginOptions.map { "plugin:$INTERPRETER_PRE_COMPILER_PLUGIN_ID:$it" } +
          composePluginOptions.map { "plugin:$COMPOSE_PLUGIN_ID:$it" }
        ).toTypedArray()
      pluginOrderConstraints = arrayOf("$INTERPRETER_PRE_COMPILER_PLUGIN_ID>$COMPOSE_PLUGIN_ID")
    }

    val realOut = System.out
    val captured = java.io.ByteArrayOutputStream()
    val exit = try {
      System.setOut(java.io.PrintStream(TeeOutputStream(realOut, captured), true))
      K2JVMCompiler().exec(collector, Services.EMPTY, args)
    } finally {
      System.out.flush()
      System.setOut(realOut)
    }
    return Result(
      exitOk = exit.code == 0,
      messages = messages.toList(),
      pluginLog = captured.toString(Charsets.UTF_8).lines().filter { it.isNotBlank() },
      classesDir = outDir,
      moduleBuildDir = File(workDir, "build"),
    )
  }

  private class TeeOutputStream(
    private val a: java.io.OutputStream,
    private val b: java.io.OutputStream,
  ) : java.io.OutputStream() {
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

  /**
   * The test JVM's classpath minus this module's own compiled test classes (see the class KDoc): those
   * contain the `composestubs` re-declarations of `androidx.compose.runtime.*` and would shadow the real
   * Compose runtime.
   */
  private fun hostClasspath(): List<File> {
    val testClassesRoot = File(System.getProperty("user.dir"), "build/classes/kotlin/test").canonicalFile
    return System.getProperty("java.class.path").orEmpty().split(File.pathSeparator)
      .filter { it.isNotBlank() }.map { File(it) }
      .filter { it.exists() && it.canonicalFile != testClassesRoot }
  }

  /** The pre-plugin's own compiled classes + resources (so the ServiceLoader finds its registrar). */
  private fun prePluginRoots(): List<File> {
    val userDir = File(System.getProperty("user.dir"))
    return listOf(File(userDir, "build/classes/kotlin/main"), File(userDir, "build/resources/main"))
      .filter { it.exists() }
  }

  private fun composePluginJars(): List<File> = requiredClasspathProperty(COMPOSE_PLUGIN_CP_PROPERTY)

  fun composeRuntimeJars(): List<File> = requiredClasspathProperty(COMPOSE_RUNTIME_CP_PROPERTY)

  private fun requiredClasspathProperty(name: String): List<File> {
    val raw = System.getProperty(name)
    check(!raw.isNullOrBlank()) {
      "-D$name was not set. The real-Compose-plugin harness needs it; see the " +
        "`realComposeCompilerPlugin` / `realComposeRuntime` configurations in " +
        "interpreter-compiler-pre/build.gradle.kts. (Running this test outside Gradle will not work.)"
    }
    val files = raw.split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it) }
    val missing = files.filterNot { it.exists() }
    check(missing.isEmpty()) { "-D$name references missing files: $missing" }
    return files
  }
}
