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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File

/**
 * A real-K2 in-process JVM compiler that runs the shipped `:interpreter-compiler` plugin (its FIR + IR
 * extensions, wired through the actual `CompilerPluginRegistrar` ServiceLoader entry) over tiny Kotlin
 * sources, emitting `.class` files a test can inspect.
 *
 * Why not [InProcessKotlinCompiler]? That harness registers only the IR extension, so the plugin's FIR
 * declaration-generation extensions never run there, and the exit-registrar synthesis is a FIR pass. This
 * harness invokes `K2JVMCompiler().exec` with the plugin supplied via `pluginClasspaths` (the built
 * `build/classes/kotlin/main` + `build/resources/main` roots on the test classpath) and `pluginOptions`, i.e.
 * the exact production path (ServiceLoader → `InterpreterCompilerPluginRegistrar` → FIR + IR), in-process.
 */
internal object K2PluginCompiler {

  data class Result(
    val exitOk: Boolean,
    val messages: List<String>,
    val classesDir: File,
    /** `<workDir>/build`: the module root's build dir the manifest writer anchors under. */
    val moduleBuildDir: File,
  ) {
    fun bytesOf(internalName: String): ByteArray? =
      File(classesDir, "$internalName.class").takeIf { it.exists() }?.readBytes()

    fun emittedClassInternalNames(): List<String> =
      classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }
        .map { it.relativeTo(classesDir).path.removeSuffix(".class").replace(File.separatorChar, '/') }
        .sorted().toList()

    /** The `exit-registrars.json` the injector writes (anchored under `<workDir>/build`). */
    val exitRegistrarsJson: File
      get() = File(moduleBuildDir, ExitRegistrarManifestWriter.RELATIVE_PATH)

    val errors: List<String> get() = messages.filter { it.startsWith("ERROR") }
  }

  fun compile(
    workDir: File,
    moduleName: String,
    sources: Map<String, String>,
    pluginOptions: List<String>,
    extraClasspath: List<File> = emptyList(),
    allWarningsAsErrors: Boolean = false,
  ): Result {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    sources.forEach { (name, text) -> File(srcDir, name).writeText(text.trimIndent()) }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR") }
      override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
        messages += "${severity.name}: $message"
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
      pluginClasspaths = pluginRoots().map { it.absolutePath }.toTypedArray()
      this.pluginOptions = pluginOptions.map { "plugin:$INTERPRETER_COMPILER_PLUGIN_ID:$it" }.toTypedArray()
      this.allWarningsAsErrors = allWarningsAsErrors
    }
    val exit = K2JVMCompiler().exec(collector, Services.EMPTY, args)
    return Result(exit.code == 0, messages.toList(), outDir, File(workDir, "build"))
  }

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty().split(File.pathSeparator)
      .filter { it.isNotBlank() }.map { File(it) }.filter { it.exists() }

  /** The plugin's own compiled classes + resources (so the ServiceLoader finds the registrar + processor). */
  private fun pluginRoots(): List<File> {
    val userDir = File(System.getProperty("user.dir"))
    return listOf(File(userDir, "build/classes/kotlin/main"), File(userDir, "build/resources/main"))
      .filter { it.exists() }
  }
}
