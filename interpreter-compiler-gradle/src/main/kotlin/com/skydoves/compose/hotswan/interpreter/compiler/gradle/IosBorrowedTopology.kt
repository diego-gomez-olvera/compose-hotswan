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

import java.io.File
import java.nio.file.Files

/**
 * The app module's klib topology, published so a leaf module's reload delta can be built inside it.
 *
 * HotSwan's iOS runtime klib `depends` on many libraries that the runtime's own build deliberately scopes
 * `compileOnly` (so applying HotSwan never moves a consumer's Compose version). As a result only a module that
 * already depends on all of them, in practice the module that owns the framework, resolves a linkable closure, and
 * [IosKlibClosure.missingDependencies] refuses every leaf by name ([iosIncompleteClosureReason]), even though the
 * leaf's declarations are otherwise eligible for the delta tier.
 *
 * A borrowed delta is built from the leaf's own klib ([IosKlibClosure.resolve]'s `roots`) and the leaf's own install
 * entry, against the app's closure, in the app's cache directories. The running process was linked against those
 * cache dylibs, so a delta built against any other set records the wrong `LC_LOAD_DYLIB` names, relocates against
 * names the bundle does not have, and `dyld` loads a second copy of the Kotlin world. Nothing in the wire format
 * names a module (the runtime takes the newest `*.hotswandelta` in `Documents` and judges it by the app's base stamp
 * and its own load commands), so a leaf's delta built in the right topology is indistinguishable from the app's.
 *
 * Gradle can answer "what do I depend on" but not "who depends on me", so the lender publishes and the borrower
 * selects: [HotSwanIosDynamicCacheTask] writes one descriptor per module whose closure resolved, and a borrower picks
 * the descriptor whose closure contains its own klib. That predicate is the relationship itself, so it needs no
 * registry of app modules, no evaluation order, and no push from a sibling.
 *
 * It is a file rather than an in-memory registry because the lender's cache task runs during an Xcode build and the
 * borrower's reload task runs later in a different Gradle invocation. A path serialises across that boundary; a
 * resolved configuration does not (the configuration cache refuses a cross-project `FileCollection`).
 */
internal data class IosBorrowedTopology(
  /** The lender's Gradle path, for the one line the borrower prints. */
  val lenderProjectPath: String,
  /** The lender's `build/hotswan-ios-dyncache/<target>`: `deps/`, `app/`, `reload/`. */
  val cacheRoot: File,
  /** The lender's generated host-framework stubs, or `null` when it generated none. */
  val stubFrameworkDir: File?,
  /** Every klib in the lender's resolved closure, absolute. */
  val klibs: List<File>,
) {

  /** The descriptor text. Line-based on purpose: `klibs` can hold well over a hundred paths. */
  fun render(): String = buildString {
    append(SCHEMA_KEY).append('=').append(SCHEMA_VERSION).append('\n')
    append(PROJECT_KEY).append('=').append(lenderProjectPath).append('\n')
    append(CACHE_ROOT_KEY).append('=').append(cacheRoot.absoluteFile.normalize().path).append('\n')
    if (stubFrameworkDir != null) {
      append(STUBS_KEY).append('=').append(stubFrameworkDir.absoluteFile.normalize().path).append('\n')
    }
    klibs.forEach { append(KLIB_KEY).append('=').append(it.absoluteFile.normalize().path).append('\n') }
  }

  /** Writes this descriptor into [registryDir], replacing whatever this lender wrote before. */
  fun writeTo(registryDir: File) {
    registryDir.mkdirs()
    val destination = File(registryDir, descriptorNameFor(lenderProjectPath))
    // Written through a temp file and renamed: a borrower reading a half-written descriptor would resolve half a
    // closure.
    val staging = File(registryDir, destination.name + ".tmp")
    staging.writeText(render())
    Files.move(
      staging.toPath(),
      destination.toPath(),
      java.nio.file.StandardCopyOption.REPLACE_EXISTING,
      java.nio.file.StandardCopyOption.ATOMIC_MOVE,
    )
  }

  /**
   * When the lender's dynamic cache was last (re)built: the newest cache image under its `deps/`, or `0` when there
   * is none to read.
   *
   * The cache dylibs are what a borrowed delta is compiled against (`konanc` binds the delta's undefined symbols to
   * the signatures it finds in `deps/`), so their mtime is the clock that answers "is this topology still the one the
   * running app was linked from?". A reload does not touch `deps/`.
   *
   * The klibs are the wrong clock: [klibs] includes the borrower's own klib, which is recompiled on every save, so a
   * rule based on klib mtimes would refuse every borrow.
   *
   * The layout is `deps/<name>/bin/lib<name>.dylib`; an entry that does not follow it contributes its own directory
   * mtime, so an unfamiliar shape degrades to a coarser witness instead of zero. One `stat` per cache, no recursion.
   */
  fun newestCacheStampMillis(): Long {
    val deps = File(cacheRoot, IosDynamicCacheLayout.DEPS_DIR)
    val entries = deps.listFiles().orEmpty()
    var newest = 0L
    for (entry in entries) {
      val image = File(File(entry, "bin"), "lib${entry.name}.dylib")
      val stamp = runCatching { (if (image.isFile) image else entry).lastModified() }.getOrNull() ?: 0L
      if (stamp > newest) newest = stamp
    }
    return newest
  }

  companion object {
    const val SCHEMA_VERSION: Int = 1
    const val DESCRIPTOR_SUFFIX: String = ".topology"

    private const val SCHEMA_KEY = "schemaVersion"
    private const val PROJECT_KEY = "projectPath"
    private const val CACHE_ROOT_KEY = "cacheRoot"
    private const val STUBS_KEY = "stubFrameworkDir"
    private const val KLIB_KEY = "klib"

    /** `:app:shared` becomes `app.shared.topology`; the root project becomes `.topology`. */
    fun descriptorNameFor(projectPath: String): String =
      projectPath.trim(':').replace(':', '.') + DESCRIPTOR_SUFFIX

    /**
     * Parses one descriptor, or returns `null` when it is unreadable, truncated, or written by a version this build
     * does not understand. The version is checked: a descriptor whose meaning changed would send `konanc` at the
     * wrong cache directories, and ignoring it (a full reload) is always safe.
     */
    fun parse(text: String): IosBorrowedTopology? {
      var schema: Int? = null
      var projectPath: String? = null
      var cacheRoot: File? = null
      var stubs: File? = null
      val klibs = mutableListOf<File>()
      for (line in text.lineSequence()) {
        val at = line.indexOf('=')
        if (at <= 0) continue
        val key = line.substring(0, at)
        val value = line.substring(at + 1)
        when (key) {
          SCHEMA_KEY -> schema = value.trim().toIntOrNull()
          PROJECT_KEY -> projectPath = value
          CACHE_ROOT_KEY -> cacheRoot = File(value)
          STUBS_KEY -> stubs = File(value)
          KLIB_KEY -> klibs += File(value)
        }
      }
      if (schema != SCHEMA_VERSION) return null
      if (projectPath == null || cacheRoot == null || klibs.isEmpty()) return null
      return IosBorrowedTopology(projectPath, cacheRoot, stubs, klibs)
    }

    /** Every descriptor in [registryDir], in a deterministic order. */
    fun readAll(registryDir: File?): List<IosBorrowedTopology> = registryDir
      ?.listFiles().orEmpty()
      .filter { it.isFile && it.name.endsWith(DESCRIPTOR_SUFFIX) }
      .sortedBy { it.name }
      .mapNotNull { file -> runCatching { file.readText() }.getOrNull()?.let(::parse) }

    /**
     * The topology [ownKlib] may be built in, or `null` when this module already owns one.
     *
     * The predicate is "a closure that contains my klib and is not mine": a module whose klib the app links is, by
     * definition, one the app's cache closure was built over. Ties are broken by project path so the result is
     * stable between runs.
     */
    fun forBorrower(
      registryDir: File?,
      ownCacheRoot: File,
      ownKlib: File?,
    ): IosBorrowedTopology? {
      val mine = ownKlib?.absoluteFile?.normalize() ?: return null
      val ownRoot = ownCacheRoot.absoluteFile.normalize()
      return readAll(registryDir)
        .filter { it.cacheRoot.absoluteFile.normalize() != ownRoot }
        .filter { candidate -> candidate.klibs.any { it.absoluteFile.normalize() == mine } }
        .minByOrNull { it.lenderProjectPath }
    }
  }
}

/**
 * A view of [realDeps] with [excluded] left out, as symlinks, under [view].
 *
 * See [IosDynamicCacheLayout.depsView] for why one entry has to disappear and why nothing under the lender's own
 * tree may be touched. The view is refreshed rather than rebuilt, and a link to a cache the lender has since deleted
 * is removed.
 *
 * @return [view]
 */
internal fun prepareIosBorrowedDepsView(realDeps: File, view: File, excluded: Set<String>): File {
  view.mkdirs()
  val wanted = realDeps.listFiles().orEmpty()
    .filter { it.name !in excluded }
    .associateBy { it.name }
  for (existing in view.listFiles().orEmpty()) {
    val target = wanted[existing.name]
    val current = runCatching { Files.readSymbolicLink(existing.toPath()).toFile() }.getOrNull()
    if (target != null && current?.absoluteFile?.normalize() == target.absoluteFile.normalize()) continue
    // `Files.delete`, not `File.deleteRecursively()`: every entry is a symlink into the lender's `deps/`, and a
    // recursive delete would follow it and remove the lender's cache.
    runCatching { Files.delete(existing.toPath()) }
  }
  for ((name, target) in wanted) {
    val link = File(view, name)
    if (Files.isSymbolicLink(link.toPath()) || link.exists()) continue
    runCatching { Files.createSymbolicLink(link.toPath(), target.absoluteFile.normalize().toPath()) }
  }
  return view
}

/**
 * The cache directory names a per-file delta for [uniqueName] must not see.
 *
 * Both spellings, because the `-Xadd-cache` no-op rule is about the library, not the kind of cache that exists for
 * it (which is also why `app/` is kept off the app module's own RELOAD path).
 */
internal fun iosBorrowedDepsExclusions(uniqueName: String): Set<String> = setOf(
  uniqueName + IosDynamicCacheLayout.CACHE_SUFFIX,
  uniqueName + IosDynamicCacheLayout.PER_FILE_SUFFIX,
)

/**
 * Everything a reload-delta build needs after the borrow decision. This is the one place that decision is made, so
 * the two callers ([HotReloadIosTask.buildIosReloadDeltaNow] and [HotSwanIosReloadDeltaTask]) cannot drift.
 */
internal data class IosDeltaTopology(
  val cacheRoot: File,
  val stubFrameworkDir: File?,
  val klibFiles: Set<File>,
  val depsView: File?,
  /** The lender's project path when this topology is borrowed, `null` when it is the module's own. */
  val borrowedFrom: String?,
  /**
   * Why this borrow may not be used, or `null` when it may. Non-null only on a borrowed topology (see
   * [iosBorrowedTopologyStaleOrNull]). The caller turns it into a `quiet` note and builds no delta, so the reload
   * takes the full leg.
   */
  val borrowRefusal: String? = null,
)

/**
 * Resolves the topology this module's delta is built in: its own, or a lender's.
 *
 * Decided by identity rather than by failure: trying the module's own closure first and borrowing when it turns out
 * incomplete would pay for a full resolve over the module's classpath on every eligible save. Here a borrow costs one
 * directory listing.
 */
internal fun iosDeltaTopologyFor(
  registryDir: File?,
  ownCacheRoot: File,
  ownKlib: File?,
  ownKlibFiles: Set<File>,
  ownStubFrameworkDir: File?,
  /**
   * When the app process this delta targets started ([iosAppLaunchStamp]), or `0` when unknown. Only a borrowed
   * topology is judged against it ([iosBorrowedTopologyStaleOrNull]); a module's own closure is rebuilt by the same
   * invocation that uses it. Defaulted so the standalone delta task, which has no simulator, is unaffected.
   */
  appLaunchStamp: Long = 0L,
): IosDeltaTopology {
  val own = IosDeltaTopology(
    cacheRoot = ownCacheRoot,
    stubFrameworkDir = ownStubFrameworkDir,
    klibFiles = ownKlibFiles,
    depsView = null,
    borrowedFrom = null,
  )
  val lender = IosBorrowedTopology.forBorrower(registryDir, ownCacheRoot, ownKlib) ?: return own
  val uniqueName = ownKlib?.let { IosKlibClosure.nodeOf(it) }?.uniqueName ?: return own
  val view = prepareIosBorrowedDepsView(
    realDeps = File(lender.cacheRoot, IosDynamicCacheLayout.DEPS_DIR),
    view = File(ownCacheRoot, BORROWED_DEPS_DIR),
    excluded = iosBorrowedDepsExclusions(uniqueName),
  )
  return IosDeltaTopology(
    cacheRoot = lender.cacheRoot,
    stubFrameworkDir = lender.stubFrameworkDir ?: ownStubFrameworkDir,
    klibFiles = lender.klibs.toSet(),
    depsView = view,
    borrowedFrom = lender.lenderProjectPath,
    borrowRefusal = iosBorrowedTopologyStaleOrNull(
      lenderProjectPath = lender.lenderProjectPath,
      newestCacheStampMillis = lender.newestCacheStampMillis(),
      appLaunchStampMillis = appLaunchStamp,
    ),
  )
}

/**
 * Whether the lender's topology is still the one the running app was linked from: the refusal message, or `null` to
 * let the borrow stand. Pure.
 *
 * The borrow decision is an identity question ("whose closure contains my klib?"), and every freshness input on this
 * path is about the borrower: `deltaFreshnessInputs` carries this module's own klib and nothing of the lender's, and
 * there is no task edge from the borrower to the lender's dynamic cache. A lender rebuilt out of band (a dependency
 * bump, a build in Xcode, another module's reload) would hand the borrower a `deps/` the running process does not
 * contain.
 *
 * The device cannot catch this: of `hotSwanJudgeDelta`'s rules, `ForeignBase` and `BaseIsNewer` abstain for a freshly
 * pushed delta, and `ClosureMoved` reads `HotSwanNativeDelta.declaredClosure`, which drops every dependency
 * beginning with `@`, while `IosMachOTools.relocate` rewrites every cache reference to `@rpath/…`. The cache closure
 * reaches the device carrying no freshness evidence, so this host-side check replaces it.
 *
 * The clock is the app launch, not the link: a cache written after the app process started cannot be inside that
 * process. The launch stamp is also tighter than the link stamp and needs no `simctl` spawn.
 *
 * `0` on either side abstains (missing information is not evidence of staleness). Equality abstains too: coarse
 * mtimes make ties ordinary, and refusing on a tie would over-refuse.
 */
internal fun iosBorrowedTopologyStaleOrNull(
  lenderProjectPath: String,
  newestCacheStampMillis: Long,
  appLaunchStampMillis: Long,
): String? {
  if (newestCacheStampMillis <= 0L || appLaunchStampMillis <= 0L) return null
  if (newestCacheStampMillis <= appLaunchStampMillis) return null
  return "hotswan-ios: note — not borrowing $lenderProjectPath's klib topology for this reload delta: " +
    "its dynamic cache was rebuilt at $newestCacheStampMillis, AFTER the app process now running " +
    "started at $appLaunchStampMillis, so the libraries the delta would be compiled against are not the " +
    "ones inside the running app. A delta built there binds by symbol name and would resolve the wrong " +
    "definitions without failing. Doing the full reload instead, which relinks everything; relaunch the " +
    "app to make this module's deltas fast again."
}

/**
 * The one line a borrowed build prints, at `quiet` so the IDE's `-q` Gradle sees it.
 */
internal fun iosBorrowedTopologyNote(lenderProjectPath: String): String =
  "hotswan-ios: this module has no klib topology of its own, so its reload delta is being built in " +
    "$lenderProjectPath's — the topology the running app was actually linked against. If it stops " +
    "applying, rebuild $lenderProjectPath once."

/** Where a borrower keeps its symlink view of the lender's `deps/`, under its own build directory. */
internal const val BORROWED_DEPS_DIR: String = "borrowed-deps"
