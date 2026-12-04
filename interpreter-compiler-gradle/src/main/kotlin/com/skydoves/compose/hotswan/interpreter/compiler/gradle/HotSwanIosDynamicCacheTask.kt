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

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Everything a `konanc` dynamic-cache build needs from Gradle, and the resolution of the klib closure it is
 * driven from.
 *
 * The klib set is an ordinary [InputFiles] collection wired to the native compilation's
 * `compileDependencyFiles`, so it can only be read at execution time: it maps through
 * `downloadKotlinNativeDistribution`, and querying it during configuration fails.
 */
@DisableCachingByDefault(because = "Drives konanc against the per-target cache directory, which is not a declared output")
public abstract class HotSwanIosNativeCacheTask : DefaultTask() {

  /** The native compilation's `compileDependencyFiles`, a superset; see [IosKlibClosure]. */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  public abstract val klibFiles: ConfigurableFileCollection

  /** The compilation's own klib output (`compilation.output.classesDirs`). */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  public abstract val appKlibFiles: ConfigurableFileCollection

  /** Root of the three-directory layout. */
  @get:Internal
  public abstract val cacheRoot: DirectoryProperty

  /** The Gradle native target name, e.g. `iosSimulatorArm64`. */
  @get:Input
  public abstract val targetName: Property<String>

  /**
   * The build-wide directory this target's klib topologies are published into and selected from:
   * `<rootProject>/build/hotswan-ios-topology/<target>`.
   *
   * A module whose closure resolves writes its descriptor here; a module whose closure cannot resolve on its
   * own (a leaf UI module; see [iosIncompleteClosureReason]) reads it back and builds its delta in the lender's
   * topology. See [IosBorrowedTopology].
   */
  @get:Internal
  public abstract val topologyRegistry: DirectoryProperty

  /** Generated empty host-framework stubs, so a cinterop klib's `-framework X` resolves. */
  @get:Internal
  public abstract val stubFrameworkDir: DirectoryProperty

  /**
   * The Kotlin/Native distribution. When unset it is derived from the resolved closure, i.e. whichever
   * distribution this build resolved, `kotlin.native.home` override included.
   */
  @get:Internal
  public abstract val konanHome: DirectoryProperty

  @get:Input
  @get:Optional
  public abstract val backendThreads: Property<Int>

  /** The single klib directory the compilation produced. */
  protected fun appKlib(): File = appKlibFiles.files.firstOrNull { it.exists() }
    ?: throw GradleException(
      "HotSwan iOS: the ${targetName.get()} compilation produced no klib to build a dynamic " +
        "cache from (looked at ${appKlibFiles.files}).",
    )

  internal fun newDriver(): IosDynamicCacheDriver = iosDynamicCacheDriver(
    // The one place that builds this module's caches, so the one place that may remove another compiler's.
    rebuildsCaches = true,
    appKlibFiles = appKlibFiles.files,
    klibFiles = klibFiles.files,
    cacheRoot = cacheRoot.get().asFile,
    targetName = targetName.get(),
    stubFrameworkDir = stubFrameworkDir.orNull?.asFile,
    konanHome = konanHome.orNull?.asFile,
    backendThreads = backendThreads.orNull,
    archiveExtractRoot = File(temporaryDir, "included"),
    info = { logger.info(it) },
    log = { logger.lifecycle(it) },
  )

  /**
   * [newDriver] against a topology that may not be this module's own.
   *
   * Only the reload-delta build may borrow. [newDriver] builds this module's own caches: a leaf module that
   * borrowed there would start filling the app's `deps/` with its own idea of the closure.
   */
  internal fun newDeltaDriver(topology: IosDeltaTopology): IosDynamicCacheDriver = iosDynamicCacheDriver(
    appKlibFiles = appKlibFiles.files,
    klibFiles = topology.klibFiles,
    cacheRoot = topology.cacheRoot,
    targetName = targetName.get(),
    stubFrameworkDir = topology.stubFrameworkDir,
    konanHome = konanHome.orNull?.asFile,
    backendThreads = backendThreads.orNull,
    archiveExtractRoot = File(temporaryDir, "included"),
    info = { logger.info(it) },
    log = { logger.lifecycle(it) },
    depsView = topology.depsView,
  )
}

/**
 * The single construction of an [IosDynamicCacheDriver] from resolved Gradle values.
 *
 * Shared by [HotSwanIosNativeCacheTask.newDriver] and by [HotReloadIosTask]'s fallback arm
 * ([HotReloadIosTask.buildIosReloadDeltaNow]), which is not a [HotSwanIosNativeCacheTask], so both build a
 * delta from identical inputs instead of two independent constructions that can drift apart.
 *
 * Every argument is a resolved value rather than a `Provider`, because the klib closure maps through
 * `downloadKotlinNativeDistribution` and can only be queried at execution time.
 */
internal fun iosDynamicCacheDriver(
  /**
   * `true` only for the task that builds this module's caches ([HotSwanIosNativeCacheTask.newDriver]): it removes caches
   * another Kotlin/Native compiler built. Every reload path reads caches (a borrowed root is another module's, and the
   * resident delta reads `installed-klib/` it is about to hand to konanc), so it refuses on a mismatch instead.
   */
  rebuildsCaches: Boolean = false,
  appKlibFiles: Set<File>,
  klibFiles: Set<File>,
  cacheRoot: File,
  targetName: String,
  stubFrameworkDir: File?,
  konanHome: File?,
  backendThreads: Int?,
  archiveExtractRoot: File,
  info: (String) -> Unit,
  log: (String) -> Unit,
  depsView: File? = null,
  onKonanMillis: (Long) -> Unit = {},
  reloadView: File? = null,
): IosDynamicCacheDriver {
  // Every refusal below is [IosDynamicCacheUnavailable] rather than a bare failure: this topology is on by
  // default on the iOS simulator, so these tasks exist on every module, including ones that can never have a
  // topology. "This module gets no delta" must read as a skip, not as a broken build.
  val app = appKlibFiles.firstOrNull { it.exists() }
    ?: throw IosDynamicCacheUnavailable(
      "the $targetName compilation produced no klib to build a dynamic cache from (looked at " +
        "$appKlibFiles). Edits here take the full reload; the ordinary build is unaffected.",
    )
  val closure = IosKlibClosure.resolve(libraries = klibFiles, roots = listOf(app))
  // An unreadable root is refused by name. The resolver skips unreadable `libraries` entries silently on purpose
  // (a native compile classpath carries non-klibs), but a root is mandatory; see [IosKlibClosure.unreadableRoots].
  if (closure.unreadableRoots.isNotEmpty()) {
    throw IosDynamicCacheUnavailable(
      "${closure.unreadableRoots.joinToString { it.path }} carries no readable klib `unique_name`, " +
        "so konanc has nothing to key a cache on. Edits here take the full reload; the ordinary " +
        "build is unaffected.",
    )
  }
  val appUniqueName = closure.uniqueNameOf(app)
    ?: throw IosDynamicCacheUnavailable(
      "${app.path} carries no readable klib `unique_name`, so konanc has nothing to key a cache on. " +
        "Edits here take the full reload; the ordinary build is unaffected.",
    )
  val missing = IosKlibClosure.missingDependencies(closure)
  if (missing.isNotEmpty()) {
    throw IosDynamicCacheUnavailable(iosIncompleteClosureReason(missing))
  }
  val konan = konanHome ?: closure.konanHome()
    ?: throw IosDynamicCacheUnavailable(
      "could not derive the Kotlin/Native distribution from the resolved klib closure " +
        "(${closure.size} libraries) — set `konanHome` explicitly to build a delta topology here. " +
        "Edits take the full reload meanwhile; the ordinary build is unaffected.",
    )
  info(
    "hotswan-ios: klib closure ${closure.size} libraries (from ${klibFiles.size} classpath entries), " +
      "app module '$appUniqueName', konan ${konan.path}",
  )
  if (rebuildsCaches) {
    if (IosDynamicCacheDriver.invalidateCachesOfAnotherCompiler(cacheRoot, konan)) {
      info("hotswan-ios: removed the dynamic caches another Kotlin/Native compiler built; ${konan.path} rebuilds them")
    }
  } else {
    IosDynamicCacheDriver.cachesOfAnotherCompiler(cacheRoot, konan)?.let { builtBy ->
      throw IosDynamicCacheUnavailable(
        "the dynamic caches under ${cacheRoot.path} were built by another Kotlin/Native compiler ($builtBy), which " +
          "this one ($konan) cannot read. The next build of the app rebuilds them; this edit takes the full reload.",
      )
    }
  }
  return IosDynamicCacheDriver(
    layout = IosDynamicCacheLayout(cacheRoot, depsView = depsView, reloadView = reloadView),
    closure = closure,
    konanHome = konan,
    target = IosKonanInvocation.konanTargetName(targetName),
    appKlib = app,
    appUniqueName = appUniqueName,
    stubFrameworkDir = stubFrameworkDir,
    archiveExtractRoot = archiveExtractRoot,
    backendThreads = backendThreads,
    log = log,
    onKonanMillis = onKonanMillis,
  )
}

/**
 * The delta topology cannot be built here, which is not a failure of the user's build.
 *
 * Thrown instead of a bare [GradleException] so callers can tell it apart from a genuine build error:
 * [HotSwanIosDynamicCacheTask] turns it into a named skip, and the reload task's `runCatching` renders it as
 * the reason no delta was produced. It still extends [GradleException], so a caller that forgets to handle it
 * fails loudly rather than shipping a half-built topology.
 */
internal class IosDynamicCacheUnavailable(
  public val reason: String,
) : GradleException(reason)

/**
 * The message for a klib closure that cannot be linked.
 *
 * This is normal in a multi-module app. The iOS reload runtime's klib manifest `depends` on many libraries
 * (Compose UI, lifecycle, savedstate, serialization), but HotSwan scopes most of them `compileOnly` so applying
 * the plugin can never move a consumer's Compose version. As a result only a module that already depends on
 * all of them (in practice the app module, the only one linked into a framework) resolves a complete closure.
 * A leaf UI module legitimately does not, and konanc would refuse it with `Unknown library`.
 *
 * So the report says this module has no delta topology of its own, its edits take the full reload, and the
 * ordinary build is unaffected.
 */
internal fun iosIncompleteClosureReason(missing: Map<String, List<String>>): String {
  val shown = missing.entries.take(3).joinToString("; ") { (library, deps) ->
    "$library needs ${deps.joinToString(", ")}"
  }
  val more = (missing.size - 3).coerceAtLeast(0)
  return "this module's klib closure is incomplete, so konanc cannot cache it ($shown" +
    (if (more > 0) ", +$more more" else "") +
    "). That is expected outside the app module: HotSwan's iOS runtime scopes its dependencies " +
    "`compileOnly` so applying the plugin never moves your Compose version, so only a module that " +
    "already depends on them resolves a full closure. Edits here take the full reload instead; the " +
    "ordinary build is unaffected."
}

/**
 * Builds the dependency closure into `deps/` and the app's own module into `app/`.
 *
 * The dependency half is a one-time cost: later runs only confirm the caches are current and rebuild the
 * libraries whose klib changed. The app half is one monolithic cache of the module under edit.
 *
 * The task declares no outputs on purpose. Registering the cache dylibs as a Gradle output would cost more to
 * fingerprint than the work it guards, and the driver answers the same question more cheaply: a cache is
 * rebuilt exactly when its `metadata.properties` is older than the klib it was built from.
 */
@DisableCachingByDefault(because = "Declares no outputs: the driver rebuilds a konanc cache when its metadata is older than the klib it was built from")
public abstract class HotSwanIosDynamicCacheTask : HotSwanIosNativeCacheTask() {

  /**
   * The module's `generated/hotswan-v2` directory, written by the compile that produced the app klib. Copied with
   * the klib when the app cache is rebuilt; see [IosDynamicCacheDriver.keepInstalledModuleKlib].
   */
  @get:Internal
  public abstract val sidecarDir: DirectoryProperty

  /** The scope of `literal-keys/` the compile writes; the snapshot takes the keys from it. */
  @get:Internal
  public abstract val literalKeysScope: Property<String>

  @TaskAction
  public fun buildCaches() {
    val driver = try {
      newDriver()
    } catch (unavailable: IosDynamicCacheUnavailable) {
      // Skip by name, never fail: this task is registered on every module the plugin is applied to, and a leaf
      // module legitimately has no linkable closure ([iosIncompleteClosureReason]).
      logger.lifecycle("HotSwan iOS: no reload-delta topology for this module — ${unavailable.reason}")
      return
    }
    val started = System.currentTimeMillis()
    val dependencies = driver.buildDependencyCaches()
    val app = driver.buildAppCache(sidecarDir.orNull?.asFile, literalKeysScope.orNull)
    val rebuilt = dependencies.count { it.rebuilt }
    val failed = (dependencies + app).filterNot { it.succeeded }
    if (failed.isEmpty()) {
      publishTopology(driver)
      logger.lifecycle(
        "HotSwan iOS: dynamic caches ready — ${dependencies.size} dependency libraries " +
          "($rebuilt rebuilt), app module ${if (app.rebuilt) "rebuilt in ${app.millis}ms" else "up to date"}, " +
          "${System.currentTimeMillis() - started}ms total",
      )
      // A cold run is the one build where this topology is expensive, and it is on by default, so name it once,
      // together with the way out. Later builds confirm the same closure in milliseconds.
      if (rebuilt >= COLD_RUN_REBUILD_THRESHOLD) {
        logger.lifecycle(
          "HotSwan iOS: that was the one-time cold build of the reload-delta topology — later builds " +
            "confirm the same closure in milliseconds. It is what lets an eligible save apply quickly " +
            "instead of relinking the whole framework. To opt out, put " +
            "`hotswanIosDynamicCache=false` in gradle.properties.",
        )
      }
      return
    }
    // Degrade, never fail, and report every failure rather than the first, so the whole list is known in one
    // go. The link that consumes these caches refuses on its own terms (it stages, so KGP's framework
    // survives), which keeps the app buildable.
    logger.warn(
      "hotswan-ios: the reload delta topology is OFF for this build — ${failed.size} of " +
        "${dependencies.size + 1} dynamic caches could not be built. Your app is unaffected: it builds " +
        "against the ordinary framework, and hot reload falls back to the full warm restart.\n" +
        failed.joinToString("\n") { "  • ${it.uniqueName}: ${it.failure}" },
    )
  }

  /**
   * Publishes this module's klib topology so a leaf module's delta can be built inside it.
   *
   * Only reached when every cache in the closure is present and current, because that is what the descriptor
   * claims: these klibs, cached under this root, are what the running image was linked against. Publishing
   * after a partial build would hand a borrower a `deps/` with holes.
   *
   * A failure to write is a warning, never a build failure: only a leaf module's delta depends on it. See
   * [IosBorrowedTopology] for why the lender publishes and the borrower selects.
   */
  private fun publishTopology(driver: IosDynamicCacheDriver) {
    val registry = topologyRegistry.orNull?.asFile ?: return
    runCatching {
      IosBorrowedTopology(
        // `Task.path` rather than a wired-in project path: available at execution time and cannot drift from
        // this task's own project.
        lenderProjectPath = path.substringBeforeLast(':').ifEmpty { ":" },
        cacheRoot = cacheRoot.get().asFile,
        stubFrameworkDir = stubFrameworkDir.orNull?.asFile,
        klibs = driver.closureKlibFiles(),
      ).writeTo(registry)
    }.onFailure {
      logger.warn(
        "hotswan-ios: this module's klib topology could not be published to ${registry.path} " +
          "(${it.javaClass.simpleName}: ${it.message}), so a leaf module's edit takes the full reload " +
          "instead of a delta. Your app is unaffected.",
      )
    }
  }

  private companion object {
    /**
     * How many rebuilt dependency caches mean "this was a cold run". Well above the handful a normal
     * dependency bump touches, so the one-time notice cannot fire on an ordinary incremental build.
     */
    const val COLD_RUN_REBUILD_THRESHOLD = 16
  }
}
