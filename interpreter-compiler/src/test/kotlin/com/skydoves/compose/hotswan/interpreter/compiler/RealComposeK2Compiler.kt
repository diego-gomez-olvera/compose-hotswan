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
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import java.io.File

/**
 * ## The real-Compose-plugin harness
 *
 * An in-process K2/JVM compiler that loads the real `androidx.compose.compiler.plugins.kotlin` plugin
 * alongside the shipped `:interpreter-compiler` plugin, wired in the same pipeline order production uses:
 *
 * ```
 * -Xcompiler-plugin-order=androidx.compose.compiler.plugins.kotlin>com.github.skydoves.compose.hotswan.compiler
 * ```
 *
 * Compose lowers `@Composable` first, and the hotswan main plugin runs on the lowered IR. That is the edge
 * `HotSwanCompilerGradlePlugin` emits for Android/JVM and the one
 * `hotswan-ios/interpreter-testbed/build.gradle.kts` wires onto its native compilations (`$composeId>$mainId`).
 *
 * ### Why this exists
 *
 * Stub fixtures compile against hand-written `androidx.compose.runtime` stubs and hand-lowered `$composer`
 * parameters, which hides a whole class of defect. For example, Compose's `ComposerLambdaMemoization`
 * rewrites every capturing non-composable lambda into `remember(caps) { <lambda> }` and gives the synthesized
 * `remember` calculation lambda the wrapped lambda's exact source offsets and identical captures. It therefore
 * hashes to the same op-19 fingerprint and can win `putIfAbsent`, registering a factory that returns
 * `Function0<Function0<Unit>>`; erasure lets that through every gate, producing a button that silently does
 * nothing.
 *
 * That defect is invisible to producer/injector parity checks: both halves agree, and a third party (Compose)
 * inserts an identically fingerprinted node between them. Only running the real lowering can surface it.
 *
 * ### Cost, and why the real-plugin tests live in their own class
 *
 * A real-plugin compile resolves the whole `androidx.compose.runtime` jar and runs every Compose FIR check
 * + IR lowering, so it is materially slower than a stub compile. Keep every real-plugin test in a class
 * named `RealCompose*Test` so the set can be tagged or split without hunting for it.
 *
 * ### Classpath plumbing
 *
 * The Compose compiler plugin jar and the Compose runtime jar are resolved by Gradle into two dedicated
 * configurations (see this module's `build.gradle.kts`) and handed over as system properties. They are
 * deliberately not on the test runtime classpath: `kotlin-compose-compiler-plugin-embeddable` ships its own
 * relocated copy of the compiler and would shadow `kotlin-compiler-embeddable` inside the in-process run.
 */
internal object RealComposeK2Compiler {

  const val COMPOSE_PLUGIN_ID: String = "androidx.compose.compiler.plugins.kotlin"

  /** System property carrying the resolved `kotlin-compose-compiler-plugin-embeddable` classpath. */
  private const val COMPOSE_PLUGIN_CP_PROPERTY = "hotswan.test.composePluginClasspath"

  /** System property carrying the resolved `androidx.compose.runtime:runtime` (JVM) classpath. */
  private const val COMPOSE_RUNTIME_CP_PROPERTY = "hotswan.test.composeRuntimeClasspath"

  /** System property carrying the resolved `:testbench` classpath; see [testbenchJars]. */
  private const val TESTBENCH_CP_PROPERTY = "hotswan.test.testbenchClasspath"

  /** The ceiling line: its `kotlin-compiler-embeddable` closure, its Compose plugin, and its version string. */
  private const val CEILING_COMPILER_CP_PROPERTY = "hotswan.ceilingCompilerJars"
  private const val CEILING_COMPOSE_PLUGIN_CP_PROPERTY = "hotswan.test.ceilingComposePluginClasspath"
  private const val CEILING_VERSION_PROPERTY = "hotswan.test.ceilingKotlinVersion"

  /** The ceiling Kotlin version, `kotlin-consumer-ceiling` in the catalog. */
  fun ceilingKotlinVersion(): String = System.getProperty(CEILING_VERSION_PROPERTY).also {
    check(!it.isNullOrBlank()) { "-D$CEILING_VERSION_PROPERTY was not set; see interpreter-compiler/build.gradle.kts" }
  }

  /**
   * The only hotswan runtime declarations a blanket compile needs to resolve. Deliberately minimal and free of
   * any `androidx.compose.runtime` re-declaration: the fixtures import the real `@Composable` / `Composer` /
   * `remember` from the resolved Compose runtime jar, which is the whole point of this harness.
   * (`interpreter-runtime-compose` is a KMP module this JVM-only test module cannot depend on; these signatures
   * are the injector's lookup contract and are pinned by the shipped runtime's own tests.)
   */
  val hotswanRuntimeStub: Map<String, String> = mapOf(
    "HotSwanRuntime.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composer

      annotation class ComposableThunk
      annotation class HotSwanGroupKeys(val anchors: IntArray)
      annotation class HotSwanExitRegistrarFn
      annotation class Reloadable
      object HotSwanDefaultOmitted

      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
        fun registerScopedContent(id: Int, invoker: (Array<Any?>, (Any?, Composer, Int) -> Unit, Composer, Int) -> Unit) {}
        fun registerMultiContent(id: Int, invoker: (Array<Any?>, Array<Any?>, Composer, Int) -> Unit) {}
        fun registerScoped2Content(id: Int, invoker: (Array<Any?>, (Any?, Any?, Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanValueExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) {}
      }
      object HotSwanFunctionRegistry { fun register(id: Int, fn: (Array<Any?>) -> Any?) {} }
      // The adapter registry. `ReloadableAdapterInjector.available` requires `HotSwanBlocks.blockFor` to resolve,
      // so WITHOUT this the whole adapter pass silently no-ops and every `adapted > 0` assertion is vacuous.
      // The PARAMETER NAMES are load-bearing: the injector binds `blockFor`'s arguments by name
      // (`PARAM_KEY` = "key", `PARAM_BASELINE` = "baseline"), so a rename here yields a call with null
      // arguments → IR-validation ICE. Signature mirrors the shipped
      // `hotswan-ios/interpreter-runtime-compose/.../HotSwanBlocks.kt:261` exactly.
      object HotSwanBlocks {
        @JvmField val installed: LinkedHashMap<Int, Any> = LinkedHashMap()
        // GENERATION-FAITHFUL, deliberately. The shipped KN runtime's `blockFor` is
        // `{ genFor(key).value; blocks.load()[key] ?: baseline }` and `install` is
        // `{ blocks += key to block; genFor(key).value++ }` — the per-key snapshot read is the ONLY
        // mechanism by which an install reaches the composition (there is no `invalidateGroupsWithKey`
        // / forced-recompose walk on the iOS leg). A stub that omitted the read would let a shell that
        // can never be RE-ENTERED after an install still pass every byte-shape gate — exactly the
        // silent-stale hole `an installed block must RUN …` closes.
        @JvmField val generations: LinkedHashMap<Int, androidx.compose.runtime.MutableState<Int>> =
          LinkedHashMap()
        fun genFor(key: Int): androidx.compose.runtime.MutableState<Int> =
          generations.getOrPut(key) { androidx.compose.runtime.mutableStateOf(0) }
        fun blockFor(key: Int, baseline: Any): Any {
          genFor(key).value // subscribe THIS key's generation to the composing scope
          return installed[key] ?: baseline
        }
        /** The shipped `install(key, stream, vpc)`'s post-decode effect: publish + bump the generation. */
        fun installBlock(key: Int, block: Any) {
          installed[key] = block
          genFor(key).value++
        }
        // The NATIVE second writer, which a reload DELTA's generated `hotswanInstallDeltaV1()` entry
        // calls once per carried declaration. The parameter NAMES are load-bearing exactly like
        // `blockFor`'s: `DeltaInstallEntryInjector` binds `key`/`block`/`valueParamCount`/`gated` BY NAME,
        // so a rename here yields a call with a null argument → IR-validation ICE. The DEFAULTS mirror the
        // shipped signature (`valueParamCount = 1`, `gated = true`) so a generated call that stopped passing
        // them would still compile here and be caught by the argument assertions rather than by a crash.
        // RECORDING, in call order, because "the entry was emitted" and "the entry installs the right keys
        // in the right order and returns the right count" are different claims and only the second matters.
        @JvmField val nativeInstalls: ArrayList<Int> = ArrayList()
        @JvmField val nativeArities: ArrayList<Int> = ArrayList()
        @JvmField val nativeGated: ArrayList<Boolean> = ArrayList()
        fun installNative(key: Int, block: Any, valueParamCount: Int = 1, gated: Boolean = true): Boolean {
          // The shipped runtime refuses above the native `ComposableLambda` ceiling and keeps the baseline;
          // the entry's returned COUNT must reflect that, so the stub refuses identically.
          if (valueParamCount > 18) return false
          nativeInstalls.add(key)
          nativeArities.add(valueParamCount)
          nativeGated.add(gated)
          installed[key] = block
          genFor(key).value++
          return true
        }
        // The slot-table gate's arming call, which `ReloadableAdapterInjector` emits at the TOP of every shell.
        // Same by-name binding as `blockFor`: the injector binds `key` by name and the composer by TYPE, so
        // renaming `key` here yields a call with a null argument → IR-validation ICE. RECORDING, because
        // `RealComposeTestbenchGateTest` proves the emitted call actually reaches the runtime by
        // RUNNING the compiled shell; a bare no-op stub could not tell "emitted" from "emitted and dead".
        @JvmField val recorded: ArrayList<Int> = ArrayList()
        fun recordComposition(key: Int, composer: Composer) { recorded.add(key) }
        // The VALUE-composable prologue consult. FAITHFUL to the shipped
        // `hotswan-ios/interpreter-runtime-compose/.../HotSwanBlocks.kt`: subscribe this key's generation
        // (the ONLY mechanism by which an install reaches the composition on the iOS leg), then invoke the
        // installed block through the value-block ABI and WRAP the result, so a legitimately-null
        // interpreted value stays distinguishable from "nothing installed". The parameter NAMES are
        // load-bearing exactly like `blockFor`'s: `ReloadableAdapterInjector` binds `key`/`args`/`c` by name.
        // Arities beyond 2 fall back to the compiled body — the shipped runtime goes to 6; the extra
        // branches would be dead weight here and a test needing them would fail loudly, not silently.
        @Suppress("UNCHECKED_CAST")
        fun consultValue(key: Int, args: Array<Any?>, c: Any): Array<Any?>? {
          genFor(key).value // subscribe: install(key) → the CALLER's scope recomposes and re-consults
          val block = installed[key] ?: return null
          val composer = c as Composer
          val r = when (args.size) {
            0 -> (block as (Composer, Int) -> Any?)(composer, 0)
            1 -> (block as (Any?, Composer, Int) -> Any?)(args[0], composer, 0)
            2 -> (block as (Any?, Any?, Composer, Int) -> Any?)(args[0], args[1], composer, 0)
            else -> return null
          }
          return arrayOf(r)
        }
      }
      object HotSwanLambdaRegistry {
        // RECORDING stub — the op-19 registrations are the subject of the memoization-wrapper pin, and the
        // only honest way to test "the registered factory produces the REAL onClick" is to RUN it. The
        // shipped runtime stores these in the same shape.
        @JvmField val registered: LinkedHashMap<Int, (Array<Any?>) -> Any?> = LinkedHashMap()
        fun register(id: Int, factory: (Array<Any?>) -> Any?) { registered[id] = factory }
      }
    """,
  )

  /**
   * @param pluginLog every diagnostic line the plugins produced during the compile, from both channels: what
   *   they wrote to `System.out`, plus every [MessageCollector] report (prefixed with its severity name,
   *   exactly as [messages] carries it).
   *
   *   Both are needed because some diagnostics (for example the `ComposableThunkInjector` registrar summary and
   *   the `ReloadableAdapterInjector` per-adapter lines) are still printed to `System.out`, a channel a real
   *   build cannot read (kotlinc runs in the Kotlin daemon, whose stdout never reaches the Gradle log), while
   *   others go through the [MessageCollector]. Unioning the two keeps every assertion working regardless of
   *   which channel a given line uses, and keeps this harness from silently going vacuous when a line moves.
   */
  data class Result(
    val exitOk: Boolean,
    val messages: List<String>,
    val pluginLog: List<String>,
    val classesDir: File,
    /** `<workDir>/build`: the module root's build dir the manifest writer anchors under. */
    val moduleBuildDir: File,
  ) {
    val errors: List<String> get() = messages.filter { it.startsWith("ERROR") }

    fun bytesOf(internalName: String): ByteArray? =
      File(classesDir, "$internalName.class").takeIf { it.exists() }?.readBytes()

    fun emittedClassInternalNames(): List<String> =
      classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }
        .map { it.relativeTo(classesDir).path.removeSuffix(".class").replace(File.separatorChar, '/') }
        .sorted().toList()

    /** The `exit-registrars.json` the injector writes (anchored under `<workDir>/build`). */
    val exitRegistrarsJson: File
      get() = File(moduleBuildDir, ExitRegistrarManifestWriter.RELATIVE_PATH)

    /** The single `[HotSwan v2] generated EXIT registrar ...` summary line, or null if none was emitted. */
    val registrarCensusLine: String?
      get() = pluginLog.singleOrNull { "generated EXIT registrar" in it }
  }

  /**
   * A child [ClassLoader] over the compile's output plus the Compose runtime, parented to the test's own
   * loader so `kotlin.jvm.functions.Function0` and friends are the same classes the test sees.
   *
   * @param extraClasspath the runtime twin of [compile]'s parameter of the same name: whatever a fixture was
   *   compiled against but cannot find at run time, because the test module deliberately does not depend on
   *   it. [testbenchJars] is the case this exists for.
   */
  fun classLoaderFor(result: Result, extraClasspath: List<File> = emptyList()): ClassLoader {
    val urls = (listOf(result.classesDir) + composeRuntimeJars() + extraClasspath).map { it.toURI().toURL() }
    return java.net.URLClassLoader(urls.toTypedArray(), RealComposeK2Compiler::class.java.classLoader)
  }

  /**
   * Run the blanket EXIT registrar the plugin generated into [result], then hand back the op-19
   * `HotSwanLambdaRegistry.registered` map (fingerprint to factory) it populated. Everything is reflective
   * because the registrar's class name carries a module hash and its runtime lives only in the child loader.
   */
  @Suppress("UNCHECKED_CAST")
  fun runRegistrarAndCollectLambdas(
    result: Result,
    loader: ClassLoader = classLoaderFor(result),
  ): Map<Int, (Array<Any?>) -> Any?> {
    // Its lambdas' classes share the prefix (a hoisted suspend lambda compiles to one), so the `$`-free name is the file.
    val registrarInternal = result.emittedClassInternalNames()
      .singleOrNull { it.substringAfterLast('/').let { n -> n.startsWith("HotSwanGeneratedExitRegistrar_") && '$' !in n } }
      ?: error("no generated EXIT registrar in ${result.emittedClassInternalNames()}")
    val registrarClass = loader.loadClass(registrarInternal.replace('/', '.'))
    // The registrar's own synthetic helpers (`...$lambda$7`) share the prefix, so match the entry point: the
    // public no-arg method whose name has no `$` suffix.
    val entryPoint = registrarClass.declaredMethods.single {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") && it.parameterCount == 0 && '$' !in it.name
    }
    entryPoint.isAccessible = true
    entryPoint.invoke(null)

    val registryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanLambdaRegistry")
    val instance = registryClass.getField("INSTANCE").get(null)
    return registryClass.getField("registered").get(instance) as Map<Int, (Array<Any?>) -> Any?>
  }

  /**
   * Compile [sources] with both plugins loaded.
   *
   * @param hotswanPluginOptions raw `key=value` options for the hotswan main plugin (e.g.
   *   `reloadAdapterBlanket=true`), prefixed with the plugin id here, exactly like [K2PluginCompiler].
   * @param jvmTarget opt-in `-jvm-target`. Left null (the compiler default, 1.8) so other tests' emitted
   *   bytecode is untouched. A fixture that inlines from the shipped Compose runtime (reading
   *   `SomeLocal.current`, whose real getter is `inline`) must raise it, or the compile fails with "Cannot
   *   inline bytecode built with JVM target 11 into bytecode that is being built with JVM target 1.8". That is
   *   a fixture-shape constraint, not a hotswan behaviour, so it is per-call rather than global.
   * @param composePluginOptions raw `key=value` options for the real Compose plugin (e.g.
   *   `sourceInformation=true`, which changes the lowered shape: `startDefaults()` gains a wrapper block; it is
   *   on in real Android/KMP debug builds). Default empty gives byte-identical compiles for other tests.
   * @param extraClasspath additional compile-classpath entries, which let a fixture extend a real external
   *   framework type (the SDK `android.jar`'s `android.widget.FrameLayout`) instead of a user-source stand-in.
   *   Empty by default.
   * @param contextParameters opt-in `-Xcontext-parameters`, needed by any fixture declaring
   *   `context(name: Type)`. Off by default.
   * @param ceiling compile with the ceiling Kotlin line (`kotlin-consumer-ceiling`) and its own Compose plugin
   *   instead of the catalog compiler, in a separate JVM; see [compileOnCeiling].
   */
  fun compile(
    workDir: File,
    moduleName: String,
    sources: Map<String, String>,
    hotswanPluginOptions: List<String> = emptyList(),
    jvmTarget: String? = null,
    composePluginOptions: List<String> = emptyList(),
    contextParameters: Boolean = false,
    extraClasspath: List<File> = emptyList(),
    ceiling: Boolean = false,
  ): Result {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    sources.forEach { (name, text) -> File(srcDir, name).writeText(text.trimIndent()) }
    if (ceiling) {
      return compileOnCeiling(
        workDir, srcDir, outDir, moduleName, hotswanPluginOptions, jvmTarget, composePluginOptions,
        contextParameters, extraClasspath,
      )
    }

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
      classpath = (hostClasspath() + composeRuntimeJars() + extraClasspath)
        .joinToString(File.pathSeparator) { it.absolutePath }
      noStdlib = true
      noReflect = true
      this.moduleName = moduleName
      jdkHome = System.getProperty("java.home")
      if (jvmTarget != null) this.jvmTarget = jvmTarget
      // Opt-in `-Xcontext-parameters`, off by default so other fixtures keep their language configuration. A
      // fixture declaring `context(x: T)` needs it; real apps that use the feature turn it on in their own build.
      if (contextParameters) this.contextParameters = true
      pluginClasspaths = (composePluginJars() + hotswanPluginRoots()).map { it.absolutePath }.toTypedArray()
      this.pluginOptions = (
        hotswanPluginOptions.map { "plugin:$INTERPRETER_COMPILER_PLUGIN_ID:$it" } +
          composePluginOptions.map { "plugin:$COMPOSE_PLUGIN_ID:$it" }
        ).toTypedArray()
      // The pipeline edge. Without it the two IR extensions run in ServiceLoader order, which depends on
      // classpath order: the hotswan pass could see unlowered `@Composable`s and every `$composer`-keyed
      // predicate would silently read false. Production always pins this.
      pluginOrderConstraints = arrayOf("$COMPOSE_PLUGIN_ID>$INTERPRETER_COMPILER_PLUGIN_ID")
    }
    // Tee `System.out`: some plugin diagnostics are still bare printlns, so the lines they carry (e.g. the
    // per-adapter `generated reloadable adapter for ...`) would otherwise be unassertable. Still forwarded to
    // the real stdout so a failing run stays debuggable. Unioned with `messages` below; see [Result].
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
      pluginLog = captured.toString(Charsets.UTF_8).lines().filter { it.isNotBlank() } + messages.toList(),
      classesDir = outDir,
      moduleBuildDir = File(workDir, "build"),
    )
  }

  /**
   * The Kotlin metadata version, `major.minor`, of the class [internalName] in [result] (`@kotlin.Metadata(mv = ...)`),
   * or null when it carries none: which compiler line produced a class, read off the class itself.
   */
  fun metadataVersionOf(result: Result, internalName: String): String? {
    val bytes = result.bytesOf(internalName) ?: return null
    val node = ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_CODE) }
    val values = node.visibleAnnotations?.firstOrNull { it.desc == "Lkotlin/Metadata;" }?.values ?: return null
    val mv = values.chunked(2).firstOrNull { it[0] == "mv" }?.get(1) as? List<*> ?: return null
    return mv.take(2).joinToString(".")
  }

  /**
   * [compile] on the ceiling line. The ceiling `kotlinc` and this test's catalog one cannot share a JVM, so it runs
   * as its own process with the same arguments: both plugins over `-Xplugin`, the same plugin order, and a compile
   * classpath of the ceiling stdlib, the Compose runtime and [extraClasspath]. The host classpath is not passed: it
   * carries the catalog stdlib, which the ceiling compiler would read as an older library.
   *
   * Every line the process printed is [Result.pluginLog]; its `error:` / `warning:` / `info:` lines are also
   * [Result.messages], under the severity names the in-process collector uses.
   */
  private fun compileOnCeiling(
    workDir: File,
    srcDir: File,
    outDir: File,
    moduleName: String,
    hotswanPluginOptions: List<String>,
    jvmTarget: String?,
    composePluginOptions: List<String>,
    contextParameters: Boolean,
    extraClasspath: List<File>,
  ): Result {
    val compilerCp = requiredClasspathProperty(CEILING_COMPILER_CP_PROPERTY)
    val stdlib = compilerCp.filter { it.name.startsWith("kotlin-stdlib-") && it.extension == "jar" }
    check(stdlib.isNotEmpty()) { "no kotlin-stdlib in -D$CEILING_COMPILER_CP_PROPERTY: $compilerCp" }
    val options = hotswanPluginOptions.map { "plugin:$INTERPRETER_COMPILER_PLUGIN_ID:$it" } +
      composePluginOptions.map { "plugin:$COMPOSE_PLUGIN_ID:$it" }
    // `-P` splits its value on commas, so one option per flag, and none may contain one.
    options.firstOrNull { ',' in it }?.let { error("a ceiling compile cannot pass an option containing ',': $it") }
    val args = buildList {
      add(srcDir.absolutePath)
      addAll(listOf("-d", outDir.absolutePath, "-module-name", moduleName))
      addAll(listOf("-jdk-home", System.getProperty("java.home"), "-no-stdlib", "-no-reflect"))
      addAll(listOf("-cp", (stdlib + composeRuntimeJars() + extraClasspath).joinToString(File.pathSeparator)))
      if (jvmTarget != null) addAll(listOf("-jvm-target", jvmTarget))
      if (contextParameters) add("-Xcontext-parameters")
      val plugins = requiredClasspathProperty(CEILING_COMPOSE_PLUGIN_CP_PROPERTY) + hotswanPluginRoots()
      add("-Xplugin=" + plugins.joinToString(",") { it.absolutePath })
      options.forEach { addAll(listOf("-P", it)) }
      add("-Xcompiler-plugin-order=$COMPOSE_PLUGIN_ID>$INTERPRETER_COMPILER_PLUGIN_ID")
    }
    val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process = ProcessBuilder(
      listOf(javaBin, "-Xmx1g", "-cp", compilerCp.joinToString(File.pathSeparator)) +
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler" + args,
    ).directory(workDir).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readLines()
    check(process.waitFor(5, java.util.concurrent.TimeUnit.MINUTES)) { "the ceiling compile did not finish" }
    val severity = Regex("(?:^|: )(error|warning|info): (.*)")
    val messages = output.mapNotNull { line ->
      severity.find(line)?.let { "${it.groupValues[1].uppercase()}: ${it.groupValues[2]}" }
    }
    return Result(
      exitOk = process.exitValue() == 0,
      messages = messages,
      pluginLog = output.filter { it.isNotBlank() },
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

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty().split(File.pathSeparator)
      .filter { it.isNotBlank() }.map { File(it) }.filter { it.exists() }

  /** The plugin's own compiled classes + resources (so the ServiceLoader finds the registrar + processor). */
  private fun hotswanPluginRoots(): List<File> {
    val userDir = File(System.getProperty("user.dir"))
    return listOf(File(userDir, "build/classes/kotlin/main"), File(userDir, "build/resources/main"))
      .filter { it.exists() }
  }

  private fun composePluginJars(): List<File> = requiredClasspathProperty(COMPOSE_PLUGIN_CP_PROPERTY)

  fun composeRuntimeJars(): List<File> = requiredClasspathProperty(COMPOSE_RUNTIME_CP_PROPERTY)

  /**
   * The `:testbench` classpath: `com.skydoves.compose.hotswan.testbench.Harness`, the headless Compose
   * composition host shared by fixtures.
   *
   * Hand it to both halves, or the fixture only half-arrives:
   *
   * ```kotlin
   * val testbench = RealComposeK2Compiler.testbenchJars()
   * val r = compile(..., extraClasspath = testbench)            // the fixture resolves Harness
   * val loader = classLoaderFor(r, extraClasspath = testbench)  // ...and can load it
   * ```
   *
   * The compile half decides whether the fixture builds; the loader half decides whether it runs. Given only
   * the first, the failure is a `NoClassDefFoundError` inside the reflective call, far from its cause.
   * `:testbench` is not a `testImplementation` of this module on purpose: it carries
   * `api(androidx.compose.runtime)`, and this module's default test classpath must stay Compose-free (see the
   * `testbenchHarness` configuration in `interpreter-compiler/build.gradle.kts`).
   */
  fun testbenchJars(): List<File> = requiredClasspathProperty(TESTBENCH_CP_PROPERTY)

  private fun requiredClasspathProperty(name: String): List<File> {
    val raw = System.getProperty(name)
    check(!raw.isNullOrBlank()) {
      "-D$name was not set. The real-Compose-plugin harness needs it; see the " +
        "`realComposeCompilerPlugin` / `realComposeRuntime` configurations in " +
        "interpreter-compiler/build.gradle.kts. (Running this test outside Gradle will not work.)"
    }
    val files = raw.split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it) }
    val missing = files.filterNot { it.exists() }
    check(missing.isEmpty()) { "-D$name references missing files: $missing" }
    return files
  }
}
