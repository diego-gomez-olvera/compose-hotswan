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

import org.gradle.api.GradleException
import java.io.File
import java.util.concurrent.Executors

/**
 * Drives `konanc` over the three-directory dynamic-cache layout: the dependency closure into `deps/`, the app's own
 * module into `app/`, one edited source file into `reload/`, and the dynamic framework that consumes them.
 *
 * The decisions live in pure, unit-tested code ([IosKlibClosure], [IosKonanInvocation], [IosDynamicCacheLayout]); this
 * class only sequences them and runs the compiler, keeping the part that needs a Kotlin/Native toolchain thin.
 */
internal class IosDynamicCacheDriver(
  private val layout: IosDynamicCacheLayout,
  private val closure: IosKlibClosure,
  private val konanHome: File,
  private val target: String,
  private val appKlib: File,
  private val appUniqueName: String,
  private val stubFrameworkDir: File?,
  private val archiveExtractRoot: File,
  private val backendThreads: Int?,
  private val log: (String) -> Unit,
  /**
   * The delta's `konanc` wall time in ms, reported as soon as it is measured. [log] is wired to `logger.info`, which
   * the IDE's `-q` invocation drops, so the number reaches the reload's stage line through this callback instead.
   * Defaulted to a no-op for the cache and link paths, which have no stage line.
   */
  private val onKonanMillis: (Long) -> Unit = {},
  /**
   * How many `konanc` invocations may run at once inside one dependency level.
   *
   * Deliberately far below the core count: each invocation is its own JVM with its own Kotlin/Native backend (itself
   * threaded via [backendThreads]), so the constraint is memory, and getting it wrong means an OOM during the user's
   * Xcode build. Four makes the cold closure affordable while leaving a laptop usable.
   */
  private val cacheBuildConcurrency: Int = DEFAULT_CACHE_BUILD_CONCURRENCY,
) {

  /**
   * One cache build: what it was, whether it ran, how long it took, and, when `konanc` refused, why, as text rather
   * than an exception. A failure is data the caller degrades on (the tier refuses by name), so one library that fails
   * to cache cannot break the developer's app build.
   */
  data class CacheBuild(
    val uniqueName: String,
    val rebuilt: Boolean,
    val millis: Long,
    val failure: String? = null,
  ) {
    val succeeded: Boolean get() = failure == null
  }

  /**
   * Builds (or refreshes) a dynamic cache for every closure library except the app's own module, dependencies first:
   * one dependency level at a time, concurrently within a level.
   *
   * A cache whose `metadata.properties` is at least as new as its klib is left alone; a stale one is deleted before the
   * rebuild, because `-Xadd-cache` would otherwise exit 0 and write nothing.
   *
   * The level partition ([IosKlibClosure.dependencyLevels]) makes the concurrency sound: `konanc` needs a library's
   * dependencies cached before it, and a level boundary is that barrier.
   *
   * Failures do not stop the run: every library still gets its attempt, and the whole list is returned so the caller
   * can report all failures at once.
   */
  fun buildDependencyCaches(): List<CacheBuild> {
    val names = closure.topologicalOrder().filter { it != appUniqueName }
    val out = ArrayList<CacheBuild>(names.size)
    for (level in closure.dependencyLevels(names)) {
      out += runLevel(level)
    }
    return out
  }

  /**
   * Builds one dependency level. Concurrency is bounded by [cacheBuildConcurrency], and results come back in the
   * level's own (sorted) order, never completion order, so a build log is reproducible.
   */
  private fun runLevel(level: List<String>): List<CacheBuild> {
    if (level.size == 1 || cacheBuildConcurrency <= 1) {
      return level.map { name ->
        buildMonolithicCache(name, closure.nodes.getValue(name).file, IosCachePurpose.DEPS)
      }
    }
    val pool = Executors.newFixedThreadPool(minOf(cacheBuildConcurrency, level.size)) { runnable ->
      Thread(runnable, "hotswan-ios-cache").apply { isDaemon = true }
    }
    return try {
      level
        .map { name ->
          pool.submit<CacheBuild> {
            buildMonolithicCache(name, closure.nodes.getValue(name).file, IosCachePurpose.DEPS)
          }
        }
        .mapIndexed { index, future ->
          runCatching { future.get() }.getOrElse { t ->
            // A throw from inside the pool is a HotSwan bug, not a konanc refusal, but it still must not escape as a
            // build failure.
            CacheBuild(level[index], rebuilt = false, millis = 0, failure = t.message ?: t.toString())
          }
        }
    } finally {
      pool.shutdown()
    }
  }

  /**
   * The app's own module as one monolithic cache under `app/`. [sidecars] is the module's `generated/hotswan-v2`, the
   * files the compile that produced [appKlib] wrote beside it; see [keepInstalledModuleKlib].
   */
  fun buildAppCache(sidecars: File? = null, literalKeysScope: String? = null): CacheBuild =
    buildMonolithicCache(appUniqueName, appKlib, IosCachePurpose.APP)
      .also { if (it.succeeded) keepInstalledModuleKlib(sidecars, literalKeysScope) }

  /**
   * Keeps the klib `app/`'s cache was built from at [installedModuleKlib], with the sidecars the same compile wrote
   * ([installedModuleSidecars]).
   *
   * konanc does not check a dependency's cache against the dependency's klib, so the resident one-file compile has to
   * compile against exactly the klib the running app's module cache came from, while the module's own klib moves with
   * every later Gradle compile. The recorded argv, the manifest and the promotion set have to describe that same build,
   * so they are copied in the same step: a dirty set, a library path or a promotion status taken from a later compile
   * would be silently wrong.
   *
   * Taken whenever there is no whole snapshot of this cache: none, one for another cache (its stamp), one missing a
   * file a newer plugin keeps ([INSTALLED_REQUIRED_NAMES]), or one a resident compile marked stale because a library it
   * names moved ([INSTALLED_STALE_NAME]). That also applies to a cache found current: the cache task runs after the
   * module compile, which re-executes (or is restored from the build cache) whenever a resident merge rewrote one of
   * its declared outputs, so the sidecars beside [appKlib] are that compile's. A copy that fails removes the old one,
   * so a stale copy is never read.
   */
  internal fun keepInstalledModuleKlib(sidecars: File?, literalKeysScope: String? = null) {
    val marker = File(File(layout.app, layout.cacheDirectoryName(appUniqueName, perFile = false)), CACHE_METADATA)
    if (!marker.isFile) return
    val home = installedModuleKlibHome(layout, appUniqueName)
    val stamp = File(home.parentFile, "${home.name}$INSTALLED_KLIB_STAMP_SUFFIX")
    val cacheStamp = marker.lastModified().toString()
    val kept = File(home, INSTALLED_SIDECARS_DIR)
    val whole = INSTALLED_REQUIRED_NAMES.all { File(kept, it).isFile } && !File(kept, INSTALLED_STALE_NAME).exists()
    if (installedModuleKlib(layout, appUniqueName) != null && runCatching { stamp.readText() }.getOrNull() == cacheStamp && whole) return
    // The klib keeps its own name inside the home, so a packed `.klib` keeps the extension konanc reads it by.
    val staging = File(home.parentFile, ".${home.name}.staging")
    val copied = runCatching {
      staging.deleteRecursively()
      check(appKlib.copyRecursively(File(staging, appKlib.name), overwrite = true)) { "copy of ${appKlib.path} failed" }
      val sidecarCopy = File(staging, INSTALLED_SIDECARS_DIR).apply { mkdirs() }
      for (name in INSTALLED_SIDECAR_NAMES) {
        val from = iosInstalledSidecarSource(sidecars ?: continue, name, literalKeysScope)
        if (from.exists()) check(from.copyRecursively(File(sidecarCopy, name), overwrite = true)) { "copy of ${from.path} failed" }
      }
      // The libraries and plugins the argv names, as they are now: what this build compiled with ([IosResidentInputs]).
      IosResidentArgv.read(File(sidecarCopy, File(IosResidentArgv.RELATIVE_PATH).name))?.let { argv ->
        File(sidecarCopy, IosResidentInputs.FILE_NAME).writeText(IosResidentInputs.render(IosResidentInputs.stampsOf(argv)))
      }
      // The klibs these caches were built over, less the module's own (the copy above stands for it): the closure a
      // resident unit's delta resolves. The argv cannot give it, since konanc adds the platform klibs itself.
      File(sidecarCopy, INSTALLED_CLOSURE_NAME).writeText(
        closureKlibFiles().filter { it.absoluteFile != appKlib.absoluteFile }.joinToString("") { it.absolutePath + "\n" },
      )
      home.deleteRecursively()
      stamp.delete()
      check(staging.renameTo(home)) { "rename onto ${home.path} failed" }
      stamp.writeText(cacheStamp)
    }
    if (copied.isFailure) {
      staging.deleteRecursively()
      home.deleteRecursively()
      stamp.delete()
      log("hotswan-ios: the installed module klib could not be kept (${copied.exceptionOrNull()?.message}); a resident compile has none")
    }
  }

  /**
   * Every klib in the resolved closure, sorted: what this module publishes so a leaf module can build its delta in this
   * topology ([IosBorrowedTopology]). The resolved closure rather than the raw classpath: it is the set the caches
   * under `deps/` were built over, it already includes the platform klibs the borrower derives `konanHome()` from, and
   * it is much smaller.
   */
  fun closureKlibFiles(): List<File> = closure.nodes.values.map { it.file }.sortedBy { it.path }

  /**
   * One cache build, returned as data in every outcome; this function must not throw.
   *
   * [CacheBuild.failure] already turns `konanc`'s own refusal into data, but the steps around that call can throw too:
   * [IosDynamicCacheLayout.requireAddCacheWillRun] raises on a cache that would silently no-op, a `konanHome` naming a
   * missing `konanc` makes `ProcessBuilder.start` throw `IOException`, and the included-archive extraction reads zip
   * entries. Whether [runLevel] takes its sequential or concurrent branch depends on a level's size and
   * [cacheBuildConcurrency], so both must behave the same.
   *
   * This chain is on by default on the iOS simulator and hangs off `embedAndSignAppleFrameworkForXcode`, so an escape
   * would fail the consumer's Xcode build over a reload feature. Nothing is swallowed: the diagnosis becomes the
   * build's [CacheBuild.failure], and [HotSwanIosDynamicCacheTask] prints every failure by name, noting that the app is
   * unaffected and the edit takes the full reload.
   *
   * `Exception`, deliberately not `Throwable`: an `OutOfMemoryError` is not a cache that "could not be built".
   */
  private fun buildMonolithicCache(
    uniqueName: String,
    klib: File,
    purpose: IosCachePurpose,
  ): CacheBuild {
    val started = System.currentTimeMillis()
    return try {
      buildMonolithicCacheOrThrow(uniqueName, klib, purpose)
    } catch (failure: Exception) {
      CacheBuild(
        uniqueName,
        rebuilt = false,
        millis = System.currentTimeMillis() - started,
        failure = "the $purpose dynamic cache for '$uniqueName' could not be prepared " +
          "(${failure.javaClass.simpleName}): ${failure.message ?: "no message"}",
      )
    }
  }

  private fun buildMonolithicCacheOrThrow(
    uniqueName: String,
    klib: File,
    purpose: IosCachePurpose,
  ): CacheBuild {
    val cacheDir = File(layout.prepare(purpose), layout.cacheDirectoryName(uniqueName, perFile = false))
    if (isFresh(cacheDir, klib)) return CacheBuild(uniqueName, rebuilt = false, millis = 0)
    cacheDir.deleteRecursively()
    layout.requireAddCacheWillRun(uniqueName, purpose)

    val arguments = IosKonanInvocation.dynamicCacheArguments(
      konanHome = konanHome,
      target = target,
      layout = layout,
      purpose = purpose,
      klib = klib,
      uniqueName = uniqueName,
      closure = closure,
      includedArchives = IosKlibClosure.includedArchives(klib, archiveExtractRoot),
      stubFrameworkDir = stubFrameworkDir,
      backendThreads = backendThreads,
    )
    val started = System.currentTimeMillis()
    val result = IosMachOTools.run(arguments)
    val millis = System.currentTimeMillis() - started
    if (!result.succeeded || !cacheDir.isDirectory) {
      // Leave nothing half-written: an incomplete cache directory would read as fresh on the next build (`isFresh` only
      // compares mtimes) and break every later link.
      cacheDir.deleteRecursively()
      return CacheBuild(
        uniqueName,
        rebuilt = false,
        millis = millis,
        failure = "konanc could not build the $purpose dynamic cache for '$uniqueName' " +
          "(exit ${result.exitCode}, ${millis}ms): ${result.output.takeLast(2000)}",
      )
    }
    log("hotswan-ios: cached $uniqueName in ${millis}ms")
    return CacheBuild(uniqueName, rebuilt = true, millis = millis)
  }

  /**
   * Builds the reload delta, a per-file dynamic cache of the compiler-generated
   * [install entry file][IosDeltaEntry.KLIB_FILE_PATH], and returns its dylib.
   *
   * The entry file, not the edited source file: the entry's body is the edited composable's lowered lambda deep-copied
   * under it, so caching that one file yields a single image carrying both the new code and the `kfun:` symbol the
   * runtime resolves. Caching the edited `.kt` yields an image with no entry, which `HotSwanNativeDelta.load` refuses,
   * and caching both yields two images, which the runtime does not accept. See [IosDeltaEntry].
   *
   * `reload/` is cleared first: `-Xmake-per-file-cache` has the same silent no-op as any `-Xadd-cache`, so a previous
   * delta left in the write directory would make this build "succeed" with the previous edit's code.
   */
  fun buildDelta(purpose: IosCachePurpose = IosCachePurpose.RELOAD): File {
    val arguments = preparePerFileCache(IosDeltaEntry.KLIB_FILE_PATH, purpose)
    val started = System.currentTimeMillis()
    val result = runKonanForDelta(arguments)
    val millis = System.currentTimeMillis() - started
    check(result.succeeded) {
      "HotSwan iOS: konanc could not build a reload delta (exit ${result.exitCode}, ${millis}ms). " +
        "If it says \"No file with path ${IosDeltaEntry.KLIB_FILE_PATH} is found in klib\", this klib " +
        "carries no install entry, and there are TWO ways to get there: the module was compiled without " +
        "the `${IosDeltaEntry.OPTION_KEY}` plugin option at all, OR it was compiled WITH it and the " +
        "option named no declaration that lives in THIS module — a fully-qualified name from a " +
        "different module is accepted by the property and then silently carries nothing. Check that the " +
        "names you passed appear in this module's `op-stream-adapter-subjects.json`: " +
        "${result.output.takeLast(6000)}"
    }
    val perFileRoot = File(layout.reload, layout.cacheDirectoryName(appUniqueName, perFile = true))
    // The sub-cache is named `<fqName>.<hash>`, so the entry's is the one in the delta package. Selected by name rather
    // than as "the only one there", so a multi-file delta could not silently ship whichever dylib sorted first.
    val delta = perFileRoot.listFiles().orEmpty().sortedBy { it.name }
      .filter { it.name.startsWith(IosDeltaEntry.PACKAGE) }
      .firstNotNullOfOrNull { entry -> File(entry, "bin/lib${entry.name}.dylib").takeIf { it.isFile } }
    checkNotNull(delta) {
      "HotSwan iOS: konanc reported success but wrote no delta for '${IosDeltaEntry.PACKAGE}' under " +
        "${perFileRoot.path} (found: ${perFileRoot.list().orEmpty().joinToString().ifEmpty { "nothing" }}). " +
        "That is the -Xadd-cache silent no-op: a cache for '$appUniqueName' was visible on the " +
        "reload path."
    }
    requireEntryExport(delta)
    // Reported before the log line, so a log level that drops `log` cannot drop the measurement.
    onKonanMillis(millis)
    log("hotswan-ios: delta ${delta.name} ${delta.length()} B in ${millis}ms")
    return delta
  }

  /**
   * The command line for a per-file dynamic cache of [fileToCache] (a path as the klib records it), with the write
   * directory cleared and the no-op rule checked first. Used by [buildDelta] for the install entry, and by the resident
   * warm-up for an ordinary source (run on the warm worker only: a spawned `konanc` warms nothing that outlives it).
   */
  fun preparePerFileCache(fileToCache: String, purpose: IosCachePurpose): List<String> {
    layout.reload.deleteRecursively()
    layout.prepare(purpose)
    layout.requireAddCacheWillRun(appUniqueName, purpose, perFile = true)
    return IosKonanInvocation.dynamicCacheArguments(
      konanHome = konanHome,
      target = target,
      layout = layout,
      purpose = purpose,
      klib = appKlib,
      uniqueName = appUniqueName,
      closure = closure,
      includedArchives = IosKlibClosure.includedArchives(appKlib, archiveExtractRoot),
      stubFrameworkDir = stubFrameworkDir,
      perFile = true,
      fileToCache = fileToCache,
      backendThreads = backendThreads,
    )
  }

  /**
   * Runs the delta's `konanc` on the warm compiler when there is one, else on a fresh process.
   *
   * This is the one compiler invocation on the inner loop, and the reason [IosKonanWorkers] exists: a fresh JVM pays
   * boot and the compiler jar's class loading on every save.
   *
   * Every way the worker can be unavailable (missing distribution jar, a process that will not start, an unparseable
   * frame, a timeout, `-Dhotswan.iosKonanWorker=false`) yields `null` and falls back to the spawn. A non-zero exit from
   * the compiler is not one of those: it comes back as a [ToolResult] and is refused by the caller like a spawned
   * `konanc`'s exit.
   *
   * The dependency caches deliberately do not come through here; see [IosKonanWorkers].
   */
  private fun runKonanForDelta(arguments: List<String>): ToolResult {
    val fromWorker = IosKonanWorkers.run(konanHome, arguments, log) ?: return IosMachOTools.run(arguments)
    if (fromWorker.succeeded || fromWorker.output.isNotBlank()) return fromWorker
    // A failure with nothing to read is a dead end. The worker captures the compiler by re-pointing
    // `System.out`/`System.err`, which moves the Java stream objects, not fd 1, so a diagnosis written through the real
    // descriptor is lost and only the exit code arrives. So the failure is re-run through the spawned compiler, whose
    // output is a pipe this process reads. Only on the failure path, and only when the worker said nothing.
    log("hotswan-ios: the warm konanc worker failed without diagnostics — re-running spawned to read them")
    return IosMachOTools.run(arguments)
  }

  /**
   * Fails the build unless [delta] is a usable delta: it must export the entry the runtime `dlsym`s, and its imports
   * must show that the entry installs something and that nothing in it went unresolved.
   *
   * A successful build is not evidence: `-p dynamic_cache` is the only shape that publishes a `kfun:` at all, and an
   * entry whose module did not qualify is simply absent; either way the first symptom would be a refusal on the device.
   * Uses `nm` on the symbol tables, never `strings`/`grep` over the binary.
   *
   * The export cannot show whether the entry installs anything (an empty entry exports the same symbol), so the
   * undefined-symbol table is judged too, by the pure [iosReloadDeltaImageRefusal].
   */
  private fun requireEntryExport(delta: File) {
    val result = IosMachOTools.run(listOf("nm", "-gU", delta.path))
    check(result.succeeded && result.output.lineSequence().any { IosDeltaEntry.NM_SYMBOL in it }) {
      "HotSwan iOS: the reload delta ${delta.name} does NOT export " +
        "`${IosDeltaEntry.MANGLED_SYMBOL}`, so `HotSwanNativeDelta.load` would refuse it on the " +
        "device. The delta build selected ${IosDeltaEntry.KLIB_FILE_PATH} but the compiler carried " +
        "no declaration into it — check the build log for `[HotSwan v2] reload delta cannot carry`."
    }
    val undefined = IosMachOTools.run(listOf("nm", "-u", delta.path))
    iosReloadDeltaImageRefusal(undefined.succeeded, undefined.output)?.let {
      throw GradleException("HotSwan iOS: $it")
    }
  }

  /** Outcome of a framework link. Never thrown; see [linkFramework]. */
  sealed interface FrameworkLink {
    /** The dynamic framework is in place, having replaced whatever was there. */
    data class Linked(val millis: Long) : FrameworkLink

    /**
     * The tier is off for this build and the ordinary framework is at the output, either because it was never displaced
     * or because [IosOrdinaryFramework] put it back.
     *
     * [reason] is user-facing text. [restoredOrdinaryFramework] says which of the two happened, because only one may be
     * described as "your app builds against the ordinary framework" (see [IosOrdinaryFramework]).
     */
    data class Refused(
      val reason: String,
      val restoredOrdinaryFramework: Boolean = false,
    ) : FrameworkLink

    /**
     * The link failed and the ordinary framework could not be put back, so the only framework on disk is HotSwan's own
     * from an earlier build, which loads a cache closure this build did not produce. There is no safe degrade; the
     * caller must fail the build.
     */
    data class Unrecoverable(val reason: String) : FrameworkLink
  }

  /**
   * Links the dynamic framework against `app/` + `deps/` and, only if that succeeds, moves it into [outputFramework].
   *
   * [outputFramework] is normally KGP's own binary output directory, so linking in place would leave the developer with
   * no framework at all after a `konanc` failure. The link therefore goes to a sibling staging directory and the real
   * output is touched only once the binary exists; a failure returns [FrameworkLink.Refused] and the app still builds
   * on the ordinary path.
   *
   * The staged directory keeps the same `<name>.framework` basename: Kotlin/Native derives the module name and
   * `LC_ID_DYLIB` from it.
   *
   * Staging alone is not enough: after the first delivery, what sits at [outputFramework] is HotSwan's own dynamic
   * framework from the previous run, and a refusal that leaves it in place would ship an app that dies at launch with
   * `Library not loaded: @rpath/hotswan-caches/…` (the closure it loads is the one this build failed to produce). So
   * the swap is a transaction with [ordinary] as its undo log: the ordinary framework is moved aside rather than
   * deleted when HotSwan displaces it, and a refusal puts it back. Both directions are renames, so nothing large is
   * copied.
   */
  fun linkFramework(
    outputFramework: File,
    exportedKlibs: List<File>,
    placeholderSource: File,
    extraArguments: List<String>,
    ordinary: IosOrdinaryFramework,
  ): FrameworkLink {
    val parent = outputFramework.parentFile
      ?: return FrameworkLink.Refused("the framework output ${outputFramework.path} has no parent directory")
    val staged = File(File(parent, STAGING_DIR), outputFramework.name)
    staged.parentFile.deleteRecursively()
    staged.parentFile.mkdirs()
    placeholderSource.parentFile?.mkdirs()
    placeholderSource.writeText(IosKonanInvocation.PLACEHOLDER_SOURCE_TEXT)

    val arguments = IosKonanInvocation.frameworkLinkArguments(
      konanHome = konanHome,
      target = target,
      layout = layout,
      outputFramework = staged,
      closure = closure,
      appKlib = appKlib,
      exportedKlibs = exportedKlibs,
      stubFrameworkDir = stubFrameworkDir,
      placeholderSource = placeholderSource,
      backendThreads = backendThreads,
      extraArguments = extraArguments,
    )
    val started = System.currentTimeMillis()
    // `ProcessBuilder.start` throws `IOException` when `konanc` is missing (a relocated distribution, or a `konanHome`
    // that does not resolve), and an escape here would fail the Xcode build over a reload feature, as in
    // [buildMonolithicCache]. `Exception`, deliberately not `Throwable`: an OOM is not "konanc refused".
    val result = try {
      IosMachOTools.run(arguments)
    } catch (failure: Exception) {
      ToolResult(-1, "${failure.javaClass.simpleName}: ${failure.message ?: "no message"}")
    }
    val millis = System.currentTimeMillis() - started
    val stagedBinary = File(staged, outputFramework.name.substringBefore(".framework"))
    if (!result.succeeded || !stagedBinary.isFile) {
      staged.parentFile.deleteRecursively()
      val reason = "konanc could not link ${outputFramework.name} in the dynamic-cache topology " +
        "(exit ${result.exitCode}, ${millis}ms): ${result.output.takeLast(4000)}"
      // Nothing was displaced, so a framework that is not HotSwan's is already the ordinary one and this degrade is
      // sound. One that is HotSwan's has to be given back first.
      return if (ordinary.outputIsHotSwansOwn) {
        rollBack(outputFramework, ordinary, reason)
      } else {
        FrameworkLink.Refused(reason)
      }
    }

    // The one destructive moment, and only with a proven replacement in hand. `displace` rather than delete: the
    // ordinary framework is the undo log for the two failures below.
    ordinary.displace(outputFramework)
    if (!staged.renameTo(outputFramework)) {
      // Different filesystems (or a stale handle): copy, then verify before dropping the staging copy.
      runCatching { staged.copyRecursively(outputFramework, overwrite = true) }
    }
    staged.parentFile.deleteRecursively()
    val binary = File(outputFramework, outputFramework.name.substringBefore(".framework"))
    if (!binary.isFile) {
      // The output is empty here (displaced and not replaced), so this arm rolls back whether or not what it displaced
      // was HotSwan's, unlike the refusal above.
      return rollBack(
        outputFramework,
        ordinary,
        "the dynamic framework linked but could not be moved into ${outputFramework.path}",
      )
    }
    log("hotswan-ios: linked ${outputFramework.name} ${binary.length()} B in ${millis}ms")
    return FrameworkLink.Linked(millis)
  }

  /**
   * Puts the ordinary framework back and refuses, or, when there is none to put back, reports
   * [FrameworkLink.Unrecoverable] instead of pretending the degrade happened.
   */
  private fun rollBack(
    outputFramework: File,
    ordinary: IosOrdinaryFramework,
    reason: String,
  ): FrameworkLink = if (ordinary.restore(outputFramework)) {
    FrameworkLink.Refused(reason, restoredOrdinaryFramework = true)
  } else {
    FrameworkLink.Unrecoverable(reason)
  }

  /** By time only: [invalidateCachesOfAnotherCompiler] has already removed every cache another compiler built. */
  private fun isFresh(cacheDir: File, klib: File): Boolean {
    val marker = File(cacheDir, CACHE_METADATA)
    if (!marker.isFile) return false
    return marker.lastModified() >= newestTimestamp(klib)
  }

  internal companion object {
    const val CACHE_METADATA = "metadata.properties"

    /** Under the cache root: the Kotlin/Native distribution that built its caches. */
    const val COMPILER_STAMP = "compiler.txt"

    /**
     * Removes the caches under [root] when a Kotlin/Native distribution other than [konanHome] built them, and records
     * [konanHome]; returns whether anything was removed. [isFresh] compares a cache with its klib by time, and a
     * distribution's own klibs are dated 1970, so after a Kotlin version switch every cache read as fresh: konanc then
     * crashed reading another version's caches (ArrayIndexOutOfBoundsException) or failed on a stdlib file only that
     * version has, and the reload delta stayed off until a clean. Caches with no record are of unknown origin and go
     * too. Only the task that builds the caches calls this; a reload path refuses through [cachesOfAnotherCompiler].
     * The borrowed view ([BORROWED_DEPS_DIR]) is left alone: its entries link into another module's caches.
     */
    fun invalidateCachesOfAnotherCompiler(root: File, konanHome: File): Boolean {
      val stamp = File(root, COMPILER_STAMP)
      val identity = konanHome.canonicalPath
      if (stamp.isFile && stamp.readText().trim() == identity) return false
      val owned = listOf(
        IosDynamicCacheLayout.DEPS_DIR,
        IosDynamicCacheLayout.APP_DIR,
        IosDynamicCacheLayout.RELOAD_DIR,
        INSTALLED_KLIB_DIR,
      ).map { File(root, it) }.filter { it.exists() }
      // Recorded only once every cache is gone: a cache left behind would read as fresh under the new record.
      val left = owned.filterNot { it.deleteRecursively() }
      if (left.isNotEmpty()) {
        throw IosDynamicCacheUnavailable(
          "could not remove ${left.joinToString { it.path }}, which another Kotlin/Native compiler built. Delete it; " +
            "edits take the full reload meanwhile.",
        )
      }
      root.mkdirs()
      stamp.writeText(identity)
      return owned.isNotEmpty()
    }

    /**
     * The distribution recorded as having built [root]'s caches when it is not [konanHome], or `null`: the same record,
     * no record (caches from before HotSwan kept one, read as they always were), or no caches.
     */
    fun cachesOfAnotherCompiler(root: File, konanHome: File): String? {
      val recorded = File(root, COMPILER_STAMP).takeIf { it.isFile }?.readText()?.trim() ?: return null
      return recorded.takeIf { it != konanHome.canonicalPath }
    }

    /** Beside the copy: the app cache marker's mtime it was taken for. */
    const val INSTALLED_KLIB_STAMP_SUFFIX = ".cache-stamp"

    /** The directory [keepInstalledModuleKlib] keeps [uniqueName]'s klib in, under the klib's own name. */
    fun installedModuleKlibHome(layout: IosDynamicCacheLayout, uniqueName: String): File =
      File(File(layout.root, INSTALLED_KLIB_DIR), uniqueName.replace(Regex("[^A-Za-z0-9._-]"), "_"))

    /** Under the cache root: one directory per module whose installed klib and sidecars are kept. */
    const val INSTALLED_KLIB_DIR: String = "installed-klib"

    /** The klib the app cache of [uniqueName] was built from, or `null` when none was kept. */
    fun installedModuleKlib(layout: IosDynamicCacheLayout, uniqueName: String): File? =
      installedModuleKlibHome(layout, uniqueName).listFiles()?.singleOrNull { !it.name.startsWith(".") }

    /** Dot-prefixed, so [installedModuleKlib]'s one visible entry stays the klib. */
    const val INSTALLED_SIDECARS_DIR = ".hotswan-sidecars"

    /** Beside the kept sidecars: the resolved closure, one absolute klib path per line ([keepInstalledModuleKlib]). */
    const val INSTALLED_CLOSURE_NAME: String = "closure-klibs.txt"

    /** Beside the kept sidecars: a library a resident compile names has moved, so the next cache run retakes it. */
    const val INSTALLED_STALE_NAME: String = "stale"

    /** The files without which a kept snapshot is not whole, so the next cache run takes it again. */
    val INSTALLED_REQUIRED_NAMES: List<String> =
      listOf("op-stream-manifest.json", "resident-argv.txt", INSTALLED_CLOSURE_NAME, IosResidentInputs.FILE_NAME)

    /**
     * The compiler's literal frozen table beside `literal-keys/`. Kept, and read by a unit; not required of a kept
     * snapshot, since a module without literal patching writes none (a snapshot with keys and no table is refused).
     */
    const val LITERAL_FROZEN_NAME: String = "literal-frozen.txt"

    /**
     * What [keepInstalledModuleKlib] copies from `generated/hotswan-v2`: every file a resident save reads as its base.
     * Includes the registry ids, which are not required of a kept snapshot: the live copy is rewritten by any later
     * module compile, so only this copy says what the running app registered, and a snapshot without it only turns the
     * resident instant push off.
     */
    val INSTALLED_SIDECAR_NAMES: List<String> = listOf(
      "op-stream-manifest.json",
      "op-stream-promotion-set.json",
      "op-stream-adapter-subjects.json",
      "op-stream-adapter-exclusions.json",
      "op-stream-producer-exclusions.json",
      "literal-keys",
      LITERAL_FROZEN_NAME,
      File(IosResidentArgv.RELATIVE_PATH).name,
      EXIT_REGISTRY_IDS_FILE_NAME,
    )

    /**
     * Where the snapshot takes [name] from. The literal keys and frozen table come from the compile's own scope of
     * `literal-keys/` (declared as its output, so a cache hit restores it) when it wrote one, and are kept flat in the
     * snapshot. The shared copies are left as the last writer left them on a cache hit.
     */
    internal fun iosInstalledSidecarSource(sidecars: File, name: String, literalKeysScope: String?): File {
      val scoped = literalKeysScope?.let { File(sidecars, "literal-keys/$it") }?.takeIf { it.isDirectory }
      return when {
        scoped != null && name == "literal-keys" -> scoped
        scoped != null && name == LITERAL_FROZEN_NAME -> File(scoped, LITERAL_FROZEN_NAME)
        else -> File(sidecars, name)
      }
    }

    /** The sidecars of the build [installedModuleKlib] came from, or `null` when that build kept none. */
    fun installedModuleSidecars(layout: IosDynamicCacheLayout, uniqueName: String): File? =
      File(installedModuleKlibHome(layout, uniqueName), INSTALLED_SIDECARS_DIR).takeIf { it.isDirectory }

    /** See [cacheBuildConcurrency]. Memory-bound, not CPU-bound: do not raise this to the core count. */
    const val DEFAULT_CACHE_BUILD_CONCURRENCY = 4

    /**
     * Sibling directory the dynamic framework is linked into before it may replace the real output. Dot-prefixed so the
     * `*.framework` globs Xcode and the delivery code walk do not see it. See [linkFramework].
     */
    const val STAGING_DIR = ".hotswan-staging"

    /**
     * A directory-form klib's own `lastModified` only tracks its direct children, so a project output whose IR changed
     * deep inside would look older than its cache. Walk it.
     */
    fun newestTimestamp(klib: File): Long =
      if (klib.isDirectory) klib.walkTopDown().maxOf { it.lastModified() } else klib.lastModified()
  }
}

/**
 * Custody of the framework the ordinary build would have had, so a refused link can give it back.
 *
 * [IosDynamicCacheDriver.linkFramework] writes over KGP's own `linkDebugFramework…` output directory (so the topology
 * needs no Xcode project change), which means that after the first delivery no copy of the framework the developer
 * would have had without HotSwan remains. On a rebuild, what is at the output is HotSwan's own dynamic framework from
 * the previous run, which dies at launch if the build meant to produce its cache closure refused.
 *
 * So the ordinary framework is moved aside instead of deleted, and a refusal moves it back. Both directions are
 * `renameTo` within the module's own `build/`, so the large static archive is never copied, and the build directory
 * holds exactly what an ordinary Kotlin/Native build of the module holds.
 *
 * What is kept is never stale: [restore] is only reached with [outputIsHotSwansOwn] true, i.e. the output is exactly
 * the framework HotSwan recorded delivering, which proves KGP's link task has not run since (it would have overwritten
 * the output). So the kept framework is still what that task would produce now.
 *
 * When nothing is kept (an older tree with a delivery already in place, or a partially cleaned `build/`), [restore]
 * answers `false` and the caller fails the build by name.
 */
internal class IosOrdinaryFramework(
  /** Where the ordinary framework is kept. HotSwan-owned, and never inside KGP's output directory. */
  private val shadow: File,
  /** Whether the framework at the output right now is one HotSwan itself recorded delivering. */
  val outputIsHotSwansOwn: Boolean,
) {

  /**
   * Empties the output for a proven replacement, keeping the ordinary framework if that is what was there.
   *
   * When the output is HotSwan's own, an ordinary framework kept earlier stays kept: it is still the undo log. When
   * there is no framework at the output at all, any kept copy is dropped rather than handed back later, since the
   * argument in the class doc only holds for the framework this call displaced.
   */
  fun displace(output: File) {
    if (outputIsHotSwansOwn || !binaryOf(output).isFile) {
      if (!outputIsHotSwansOwn) shadow.deleteRecursively()
      output.deleteRecursively()
      return
    }
    shadow.deleteRecursively()
    shadow.parentFile?.mkdirs()
    if (!output.renameTo(shadow)) {
      runCatching { output.copyRecursively(shadow, overwrite = true) }
      output.deleteRecursively()
    }
  }

  /**
   * Puts the ordinary framework back at [output], replacing whatever is there. Returns `false`, with nothing moved,
   * when none is kept: the caller's signal that there is no safe degrade left.
   */
  fun restore(output: File): Boolean {
    if (!binaryOf(shadow).isFile) return false
    output.deleteRecursively()
    if (!shadow.renameTo(output)) {
      runCatching { shadow.copyRecursively(output, overwrite = true) }
      shadow.deleteRecursively()
    }
    return binaryOf(output).isFile
  }

  private fun binaryOf(framework: File): File =
    File(framework, framework.name.substringBefore(".framework"))
}
