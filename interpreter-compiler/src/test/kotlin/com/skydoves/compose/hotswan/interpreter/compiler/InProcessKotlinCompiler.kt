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
@file:OptIn(
  org.jetbrains.kotlin.K1Deprecation::class,
  org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
  org.jetbrains.kotlin.config.CompilerConfiguration.Internals::class,
)

package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.diagnostics.impl.DiagnosticsCollectorImpl
import java.io.File

/**
 * Minimal in-process K2 (FIR) JVM compiler used by the fail-safe foundation tests. Compiles a set of Kotlin source
 * files with the [InterpreterIrGenerationExtension] registered (dispatch rewrite on) and emits `.class` files into a
 * fresh output dir, so a test can read the emitted `_INTERP` sibling bytes.
 *
 * This deliberately does not depend on Gradle, the published `:interpreter-compiler` jar, AGP, or Compose: the
 * success path and the backend-invalid repro shapes are both reproducible with plain Kotlin classes plus a tiny
 * `Interpreter` stub (so the rewrite's `INVOKESTATIC Interpreter.dispatch(...)` symbol resolves). Mirrors the
 * registration the real `InterpreterCompilerPluginRegistrar` performs.
 */
internal object InProcessKotlinCompiler {

  data class Result(
    val exitCode: Int,
    val messages: List<String>,
    val classesDir: File,
  ) {
    val success: Boolean get() = exitCode == 0
    fun bytesOf(internalName: String): ByteArray? {
      val f = File(classesDir, "$internalName.class")
      return if (f.exists()) f.readBytes() else null
    }

    /** The `skipped-patterns.json` the guard wrote, resolved the same way the plugin does. */
    val skippedPatternsJson: File get() = SkipLogWriter.outputFileFor(classesDir)

    /** The literal-key manifest directory, resolved the same way the plugin does. */
    val literalKeyManifestDir: File get() = LiteralKeyManifest.dirFor(classesDir)

    /** Every manifest the literal pass wrote, keyed by the `source:` field it records. */
    fun literalKeyManifests(): Map<String, List<String>> {
      val dir = literalKeyManifestDir
      val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(LiteralKeyManifest.FILE_SUFFIX) }
        ?: return emptyMap()
      return files.associate { f ->
        val lines = f.readLines()
        val source = lines.first { it.startsWith("${LiteralKeyManifest.SOURCE_FIELD}: ") }
          .removePrefix("${LiteralKeyManifest.SOURCE_FIELD}: ")
        source to lines.dropWhile { !it.startsWith("${LiteralKeyManifest.COUNT_FIELD}: ") }.drop(1)
      }
    }

    /** The refusal manifest directory, resolved the same way the plugin does. */
    val refusalManifestDir: File get() = SkipManifest.dirFor(classesDir)

    /** Every refusal manifest written, keyed by the `source:` field it records. */
    fun refusalManifests(): Map<String, List<String>> {
      val dir = refusalManifestDir
      val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(SkipManifest.FILE_SUFFIX) }
        ?: return emptyMap()
      return files.associate { f ->
        val lines = f.readLines()
        val source = lines.first { it.startsWith("${SkipManifest.SOURCE_FIELD}: ") }
          .removePrefix("${SkipManifest.SOURCE_FIELD}: ")
        source to lines.dropWhile { !it.startsWith("${SkipManifest.COUNT_FIELD}: ") }.drop(1)
      }
    }

    fun emittedClassInternalNames(): List<String> =
      classesDir.walkTopDown()
        .filter { it.isFile && it.extension == "class" }
        .map { it.relativeTo(classesDir).path.removeSuffix(".class").replace(File.separatorChar, '/') }
        .sorted()
        .toList()
  }

  /**
   * @param sources map of `<SimpleFileName>.kt` to source text.
   * @param skipSink optional list that captures the structured skip records the extension emitted (so a test can
   *   assert on them without parsing JSON).
   * @param extraClasspath additional classpath roots (jars / class dirs) put on the FIR/IR compile classpath on top
   *   of [hostClasspath]. With the SDK `android.jar` here, a test can compile a class extending the real
   *   `android.view.View` (an external, classpath-resident framework type, not a user-source `IrClass` in
   *   `moduleFragment.files`) and exercise K2's actual post-extension `SyntheticAccessorLowering` /
   *   `copyValueParametersToStatic` path. Declaring `android.view.View` as a user source class in the same module
   *   is a different shape (the supertype is then user-defined, so the framework-supertype detector must not key
   *   off it).
   */
  fun compile(
    workDir: File,
    sources: Map<String, String>,
    dispatchRewriteEnabled: Boolean = true,
    skipSink: MutableList<SkipRecord>? = null,
    extraClasspath: List<File> = emptyList(),
    instrumentObjects: Boolean = false,
    literalPatchingEnabled: Boolean = false,
    /**
     * `hotSwanCompiler { exclude("...") }` patterns. Defaulted empty so other callers are byte-identical; a test
     * that passes a pattern exercises the real `PerClassRouter` path, not a mock of it.
     */
    excludePatterns: List<String> = emptyList(),
    sidecarBuildDir: File? = null,
    literalKeysScope: String? = null,
    /** JVM 1.8 still lowers string templates to `StringBuilder`, a `NEW` the 17 default never emits. */
    jvmTarget: JvmTarget = JvmTarget.JVM_17,
    keepCompiledBodies: Boolean = true,
  ): Result {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    val srcFiles = sources.map { (name, text) ->
      File(srcDir, name).apply { writeText(text) }
    }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    // Kotlin 2.4 made `CompilerConfiguration.diagnosticsCollector` mandatory: the getter throws
    // `IllegalStateException: diagnostic collector is not initialized`, and because that fires inside the compile it
    // surfaces as "the compile produced nothing" rather than as a missing setting. The CLI sets it in
    // `CompilerConfigurationCreationKt`; an in-process harness must do it itself. `DiagnosticsCollectorImpl` (public
    // no-arg ctor) retains the diagnostics, so a genuine frontend error stays attributable.
    val diagnostics = DiagnosticsCollectorImpl()
    val extensions = CompilerPluginRegistrar.ExtensionStorage()

    val disposable = Disposer.newDisposable("InProcessKotlinCompiler")
    try {
      val configuration = CompilerConfiguration.create(diagnostics, collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "test-module")
        // Register the extension under test exactly like InterpreterCompilerPluginRegistrar.
        //
        // Kotlin 2.4 moved compiler-plugin extensions off the IntelliJ `Project` and onto the
        // `CompilerConfiguration`: every lookup goes through
        // `ExtensionPointUtilsKt.getCompilerExtensions(configuration, descriptor)`, which reads
        // `configuration.extensionsStorage` and throws `IllegalStateException: Extensions storage is not registered`
        // when it is absent. `IrGenerationExtension.Companion` is also an `ExtensionPointDescriptor` there, without
        // `registerExtension(Project, T)`.
        //
        // The registration body goes through production's own `registerExtensionCompat`, the by-name reflective shim
        // `InterpreterCompilerPluginRegistrar` ships, so the harness registers exactly the way a consumer build does
        // on both a 2.3.x and a 2.4.x compiler, and the shim is exercised by every fail-safe test.
        extensionsStorage = extensions
        extensions.registerExtensionCompat(
          IrGenerationExtension.Companion,
          InterpreterIrGenerationExtension(
            dispatchRewriteEnabled = dispatchRewriteEnabled,
            excludePatterns = excludePatterns,
            literalPatchingEnabled = literalPatchingEnabled,
            skipRecordSink = skipSink,
            outputDirectory = outDir,
            instrumentObjects = instrumentObjects,
            sidecarBuildDir = sidecarBuildDir,
            literalKeysScope = literalKeysScope,
            keepCompiledBodies = keepCompiledBodies,
            messageCollector = collector,
          ),
        )
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, jvmTarget)
        // K2 (FIR) frontend, matching the real plugin (supportsK2 = true), so the IR shape the extension sees is
        // identical to a consumer build.
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(hostClasspath())
        if (extraClasspath.isNotEmpty()) {
          addJvmClasspathRoots(extraClasspath.filter { it.exists() })
        }
        addKotlinSourceRoot(srcDir.absolutePath)
        // Make `java.*` resolvable: without the JDK roots the FIR frontend can't see `java.io.Serializable` (a
        // supertype of `kotlin.String`) and every compile fails before IR. Defaults JDK_HOME to the running JVM.
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }

      val ok = compileForTest(configuration, disposable)
      // One summary line naming the frontend diagnostics, in the `ERROR:`-prefixed shape `hasErrors()` and
      // every caller key off.
      if (diagnostics.hasErrors) {
        messages += "ERROR: frontend reported ${diagnostics.diagnostics.size} diagnostic(s): " +
          diagnostics.diagnostics.joinToString(", ") { runCatching { it.factory.name }.getOrDefault("?") }
      }
      // Keep srcFiles referenced so the writeText side effects aren't GC-reordered.
      check(srcFiles.isNotEmpty())
      return Result(if (ok) 0 else 1, messages.toList(), outDir)
    } finally {
      Disposer.dispose(disposable)
    }
  }

  /**
   * Classpath roots the in-process compiler needs: the JVM stdlib (so `kotlin.*`
   * resolves), the Kotlin runtime, and this test's own output (so the
   * `Interpreter` stub + repro fixtures the test writes resolve). We harvest the
   * current JVM's classpath, which under Gradle's test task already contains
   * kotlin-stdlib + kotlin-compiler-embeddable + the compiled test classes.
   */
  private fun hostClasspath(): List<File> {
    val cp = System.getProperty("java.class.path").orEmpty()
    return cp.split(File.pathSeparator)
      .filter { it.isNotBlank() }
      .map { File(it) }
      .filter { it.exists() }
  }
}
