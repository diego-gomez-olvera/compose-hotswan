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

import com.skydoves.compose.hotswan.testbench.TreeDiff
import java.io.File
import java.net.URLClassLoader

/**
 * The in-process fast path: one headless composition kept alive across cycles; each save is compiled, its real compiled
 * block installed through the generated `hotswanInstallDeltaV1()` entry, settled, and diffed.
 *
 * ```
 * start()   runtime compile + base compile (fixture + generated host) -> classloader -> Harness.start()
 * reload()  delta compile (`deltaInstallDecls=<the base's subject manifest>`) -> its own classloader
 *           -> hotswanInstallDeltaV1() -> HotSwanBlocks.installNative(funKey, block) -> settle() -> TreeDiff
 * ```
 *
 * Classloaders: a runtime loader (`com.skydoves.compose.hotswan.reload.*`, compiled once) under the app loader, with the
 * base and each delta as siblings beneath it. A delta is a full recompile, so it needs nothing from the base while
 * sharing one runtime and one `Node` class. A child of the base would resolve the recompiled `ComposableSingletons`
 * holder to the base class and silently run old lambda content.
 *
 * Covers compiler, runtime and Compose; the socket path is `SocketReloadSession`'s job.
 *
 * @param fixtureDir the `.kt` files that are the reload subject, read fresh every cycle.
 * @param workRoot scratch root; one subdirectory per compile.
 * @param rootComposable the fixture's entry point, called by the generated host.
 */
public class ReloadSession(
  public val fixtureDir: File,
  private val workRoot: File,
  private val rootComposable: String = "Root",
) {

  /** The composition is live and can be reloaded. False until a base compile has succeeded. */
  public var started: Boolean = false
    private set

  /** The adapter's own subject manifest from the base compile: what a delta is allowed to carry. */
  public var subjectKeys: List<String> = emptyList()
    private set

  private var runtimeClasses: File? = null
  private var runtimeLoader: ClassLoader? = null
  private var host: Class<*>? = null
  private var instance: Any? = null
  private var fixturePackage: String = ""

  /** Never reused, so a compile that emitted no delta entry cannot leave the previous one installable. */
  private var compiles = 0

  /** Compiles and boots. A compile failure is a result; [started] stays false and [reload] retries the base. */
  public fun start(): CycleResult = boot(emptyList(), null)

  private fun boot(refusals: List<String>, treeBefore: String?): CycleResult {
    val fixtures = readFixtures()
    if (fixtures.isEmpty()) {
      return CycleResult.failed(listOf("ERROR: no .kt fixture sources in ${fixtureDir.absolutePath}"))
    }
    fixturePackage = packageOf(fixtures) ?: return CycleResult.failed(
      listOf(
        "ERROR: the fixtures in ${fixtureDir.absolutePath} must all declare ONE package — the generated " +
          "composition host is compiled into it and calls `$rootComposable()` unqualified. Found: " +
          fixtures.entries.joinToString { (name, text) ->
            name + " -> " + (
              text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("package ") } ?: "(none)"
              )
          },
      ),
    )

    val t0 = System.nanoTime()
    val runtime = runtimeClasses ?: compileRuntime()
    if (runtime == null) {
      return CycleResult.failed(listOf("ERROR: the fast-path runtime source failed to compile"))
    }

    val base = InProcessCompiler.compile(
      workDir = File(workRoot, "base-${++compiles}"),
      moduleName = "testbenchfixture$compiles",
      sources = fixtures +
        (FixtureScaffold.HOST_FILE to FixtureScaffold.hostSource(fixturePackage, rootComposable)),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      extraClasspath = listOf(runtime),
      origins = originsOf(),
    )
    val compileMillis = millisSince(t0)
    if (!base.ok) return CycleResult.failed(base.errors, compileMillis)

    // A fresh loader per boot gives a fresh `HotSwanBlocks`, so a re-boot cannot run the previous image's blocks.
    runtimeLoader = URLClassLoader(arrayOf(runtime.toURI().toURL()), ReloadSession::class.java.classLoader)
    subjectKeys = base.adapterSubjectKeys()
    val loader = URLClassLoader(arrayOf(base.classesDir.toURI().toURL()), runtimeLoader)
    val hostClass = loader.loadClass("$fixturePackage.${FixtureScaffold.HOST_CLASS}")
    val hostInstance = hostClass.getField("INSTANCE").get(null)
    invokeUnwrapped(hostClass.getMethod("start"), hostInstance)
    host = hostClass
    instance = hostInstance
    started = true
    val tree = call("treeDump") as String

    return CycleResult(
      ok = true,
      errors = emptyList(),
      installed = 0,
      requested = subjectKeys.size,
      subjects = subjectKeys,
      booted = true,
      refusals = refusals,
      treeAfter = tree,
      // Diffed against the dropped composition, so a re-boot still shows the edit.
      treeChanges = treeBefore?.let { TreeDiff.of(it, tree).changes } ?: emptyList(),
      unified = treeBefore?.let { TreeDiff.of(it, tree).unified() } ?: "",
      compileMillis = compileMillis,
      installMillis = 0,
      settleMillis = 0,
      wallMillis = millisSince(t0),
    )
  }

  /** One reload cycle over the fixture's current contents; marked after the compile, before the install. */
  public fun reload(): CycleResult {
    if (!started) return start()
    val cycleStart = System.nanoTime()
    val fixtures = readFixtures()
    if (fixtures.isEmpty()) {
      return CycleResult.failed(listOf("ERROR: no .kt fixture sources in ${fixtureDir.absolutePath}"))
    }

    val t0 = System.nanoTime()
    val delta = InProcessCompiler.compile(
      workDir = File(workRoot, "delta-${++compiles}"),
      moduleName = "testbenchdelta$compiles",
      sources = fixtures,
      hotswanPluginOptions = listOf(
        "reloadAdapterBlanket=true",
        "deltaInstallDecls=" + subjectKeys.joinToString(";"),
      ),
      extraClasspath = listOfNotNull(runtimeClasses),
      origins = originsOf(),
    )
    val compileMillis = millisSince(t0)
    if (!delta.ok) return CycleResult.failed(delta.errors, compileMillis)

    return try {
      applyDelta(delta, compileMillis, cycleStart)
    } catch (t: Throwable) {
      // After a failed settle the slot table is unusable, so drop the composition and let the next save re-boot. The throw
      // is re-raised: for a test it is a finding. `Watch.kt` keeps going.
      dispose()
      throw t
    }
  }

  private fun applyDelta(delta: CompileResult, compileMillis: Long, cycleStart: Long): CycleResult {
    val t1 = System.nanoTime()
    call("mark")
    // Every refusal message `DeltaInstallEntryInjector` can emit, but not its `INFO:` success summary.
    val refusals = delta.pluginLog.filter {
      !it.startsWith("INFO:") &&
        ("reload delta" in it || "reload-delta option" in it || "hotswanInstallDeltaV1" in it)
    }
    val entry = delta.emittedClassInternalNames()
      .firstOrNull { it.startsWith("com/skydoves/compose/hotswan/reload/delta/") }
    // A sibling of the base loader, sharing only the runtime and the host. See the class KDoc.
    val installed = if (entry == null) {
      0
    } else {
      val deltaLoader = URLClassLoader(arrayOf(delta.classesDir.toURI().toURL()), runtimeLoader)
      val entryClass = deltaLoader.loadClass(entry.replace('/', '.'))
      val method = entryClass.getDeclaredMethod("hotswanInstallDeltaV1")
      method.isAccessible = true
      invokeUnwrapped(method, null) as Int
    }
    val installMillis = millisSince(t1)

    // The delta carried nothing (the plugin refuses all-or-nothing, for example after a rename): re-boot from source, as
    // the product falls back to a full reload, and report `booted`. Not when the adapter adapted nothing at all: that is
    // a wiring defect and must stay visible.
    if (installed == 0 && subjectKeys.isNotEmpty()) {
      val treeBefore = call("treeDump") as String
      dispose()
      return boot(refusals, treeBefore)
    }

    val t2 = System.nanoTime()
    call("measureSwap")
    val swapChanges =
      @Suppress("UNCHECKED_CAST")
      (call("swapTreeChanges") as List<String>)
    val swapBodyRuns = call("swapBodyRuns") as Int
    // Second phase: the product's own forced invalidation, on top of the same window (see `Harness.forceRecompose`).
    val forceVerdict = call("forceAndMeasure") as String
    val settleMillis = millisSince(t2)

    @Suppress("UNCHECKED_CAST")
    return CycleResult(
      ok = true,
      errors = emptyList(),
      installed = installed,
      requested = subjectKeys.size,
      treeAfter = call("treeDump") as String,
      compileMillis = compileMillis,
      installMillis = installMillis,
      settleMillis = settleMillis,
      swapTreeChanges = swapChanges,
      swapBodyRuns = swapBodyRuns,
      forceVerdict = forceVerdict,
      treeChanges = call("treeChanges") as List<String>,
      unified = call("unified") as String,
      happened = call("happened") as Boolean,
      bodyRuns = call("bodyRuns") as Int,
      groupDelta = call("groupDelta") as Int,
      keyDelta = call("keyDelta") as String,
      stateReplaced = call("stateReplaced") as Int,
      stateReplacedTypes = call("stateReplacedTypes") as List<String>,
      stateRemoved = call("stateRemoved") as Int,
      provenKept = call("provenKept") as Int,
      renderedBefore = call("renderedBefore") as String,
      renderedAfter = call("renderedAfter") as String,
      report = call("report") as String,
      refusals = refusals,
      wallMillis = millisSince(cycleStart),
    )
  }

  /** The subject keys whose adapter shell has run in the live composition. */
  @Suppress("UNCHECKED_CAST")
  public fun shellsThatRan(): List<Int> = call("shellsThatRan") as List<Int>

  /** The subject keys a delta entry has installed into the live process, in call order. */
  @Suppress("UNCHECKED_CAST")
  public fun nativeInstalls(): List<Int> = call("nativeInstalls") as List<Int>

  /** The live tree. */
  public fun treeDump(): String = call("treeDump") as String

  public fun dispose() {
    if (started) runCatching { call("dispose") }
    started = false
    host = null
    instance = null
  }

  /** Calls a generated host accessor, unwrapping `InvocationTargetException` so callers see the fixture's exception. */
  private fun call(name: String): Any? = invokeUnwrapped(
    requireNotNull(host) { "the session is not started" }.getMethod(name),
    instance,
  )

  /** Compiled once per session: the fixture's reload runtime, shared by every later compile. */
  private fun compileRuntime(): File? {
    val r = InProcessCompiler.compile(
      workDir = File(workRoot, "runtime"),
      moduleName = "testbenchruntime",
      sources = mapOf(FixtureScaffold.RUNTIME_FILE to FixtureScaffold.runtimeSource),
    )
    if (!r.ok) return null
    runtimeClasses = r.classesDir
    return r.classesDir
  }

  /** Relative path to contents, read once per cycle; recursive, so subdirectories are watched and compiled. */
  private fun readFixtures(): Map<String, String> = fixtureFiles()
    .associate { it.relativeTo(fixtureDir).path to it.readText() }

  private fun originsOf(): Map<String, String> = fixtureFiles()
    .associate { it.relativeTo(fixtureDir).path to it.absolutePath }

  private fun fixtureFiles(): List<File> =
    fixtureDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()

  /** The fixtures' single package (the generated host is compiled into it), or null when there is not exactly one. */
  private fun packageOf(fixtures: Map<String, String>): String? {
    val packages = fixtures.values.mapNotNull { text ->
      text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("package ") }
        ?.removePrefix("package ")?.trim()
    }.distinct()
    return packages.singleOrNull()
  }

  private companion object {
    fun millisSince(nanos: Long): Long = (System.nanoTime() - nanos) / 1_000_000

    /** Reflection's wrapper stripped, so the exception a caller sees is the one the fixture threw. */
    fun invokeUnwrapped(method: java.lang.reflect.Method, receiver: Any?): Any? = try {
      method.invoke(receiver)
    } catch (e: java.lang.reflect.InvocationTargetException) {
      throw e.cause ?: e
    }
  }
}

/**
 * One cycle's verdict, flattened across the classloader boundary. Only [treeChanges] says a mutation landed: a body can
 * run ([happened]) without changing the tree when it is trapped behind an unchanged skippable wrapper.
 */
public class CycleResult(
  /** The compile succeeded and the cycle completed. Says nothing about whether anything reflected. */
  public val ok: Boolean,
  /** Compiler diagnostics, with paths rewritten back to the fixture's real files. */
  public val errors: List<String>,
  /** Blocks the generated delta entry actually installed. */
  public val installed: Int,
  /** Subject keys the delta was asked to carry. `installed < requested` means something was refused. */
  public val requested: Int = 0,
  /** The adapter's subject manifest; a composable missing here can never reload. */
  public val subjects: List<String> = emptyList(),
  /** The cycle booted a composition (first start or re-boot), where every reload oracle is silent by construction. */
  public val booted: Boolean = false,
  /** The live tree after the cycle. */
  public val treeAfter: String = "",
  public val compileMillis: Long = 0,
  public val installMillis: Long = 0,
  public val settleMillis: Long = 0,
  /** The tree oracle's `+`/`-` lines: the only evidence that the reload landed. */
  public val treeChanges: List<String> = emptyList(),
  /** The tree diff after the block swap alone; an edit that appears only in [treeChanges] needed the forced pass. */
  public val swapTreeChanges: List<String> = emptyList(),
  /** Bodies that ran in phase 1. Non-zero with an empty [swapTreeChanges] is the skip signature. */
  public val swapBodyRuns: Int = 0,
  /** `Harness.forceRecompose`'s verdict: `FIRST` / `REARMED` / `FAILED` / `NO-COMPOSER`. */
  public val forceVerdict: String = "",
  public val unified: String = "",
  /** Body runs, applier ops or tree movement. Can be true on a reload that reflected nothing. */
  public val happened: Boolean = false,
  public val bodyRuns: Int = 0,
  /** The shape half of the work oracle. Non-zero on an edit that changed the composition's group count. */
  public val groupDelta: Int = 0,
  public val keyDelta: String = "{}",
  /** The state oracle: remembered slots whose identity was replaced or that left the composition. */
  public val stateReplaced: Int = 0,
  /**
   * The type of each replaced slot. A delta always replaces its hoisted `ComposableLambdaImpl`s (new code); replaced
   * state has a different type.
   */
  public val stateReplacedTypes: List<String> = emptyList(),
  public val stateRemoved: Int = 0,
  public val provenKept: Int = 0,
  public val renderedBefore: String = "",
  public val renderedAfter: String = "",
  public val report: String = "",
  /** The plugin's own `reload delta cannot carry ...` lines, when it refused the entry. */
  public val refusals: List<String> = emptyList(),
  /** The whole cycle end to end, including the fixture read and the oracle reads that the component timings omit. */
  public val wallMillis: Long = 0,
) {

  /**
   * Replaced snapshot state (`...State...` types), which always means lost memory. Raw `stateReplaced` has a floor on
   * every correct reload (new lambdas, changed prop bags), so it is not warned on.
   */
  public val replacedStates: List<String>
    get() = stateReplacedTypes.filter { "State" in it }

  /** Wall time for the whole cycle, measured end to end. See [wallMillis]. */
  public val totalMillis: Long get() = wallMillis

  /** Whether the reload reached the screen by the end of the cycle: the tree, and only the tree. */
  public val reflected: Boolean get() = treeChanges.isNotEmpty()

  /** Whether it reached the screen from the block swap alone, with nothing forcing a recomposition. */
  public val reflectedWithoutInvalidation: Boolean get() = swapTreeChanges.isNotEmpty()

  /** The swap installed and bodies ran, but the screen changed only after the forced recomposition. */
  public val neededInvalidation: Boolean
    get() = reflected && !reflectedWithoutInvalidation

  public fun timings(): String =
    "$totalMillis ms (compile $compileMillis · install $installMillis · settle $settleMillis)"

  public companion object {
    public fun failed(errors: List<String>, compileMillis: Long = 0): CycleResult =
      CycleResult(ok = false, errors = errors, installed = 0, compileMillis = compileMillis)
  }
}
