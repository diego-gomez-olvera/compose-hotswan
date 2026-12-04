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

/**
 * The three-directory Kotlin/Native dynamic-cache layout for the iOS reload leg.
 *
 * The reload delta that replaces the full framework relink is a per-file `-p dynamic_cache` image. For it to
 * resolve the app's own symbols, the app's own module must itself be consumed from a dynamic cache rather
 * than compiled into the framework, which requires three separate cache directories:
 *
 * ```
 *   <root>/deps    the klib closure, one monolithic dynamic cache per library (one-time)
 *   <root>/app     the app's own module as one monolithic dynamic cache
 *   <root>/reload  per-file reload deltas
 * ```
 *
 * Two properties of `konanc` make the split mandatory:
 *
 *  1. The write target is the first `-Xcache-directory`; every later directory is read-only input. A build
 *     that produces a cache must name its own output directory first and the inputs after.
 *
 *  2. `-Xadd-cache` silently does nothing when a cache for that library already exists in any directory on
 *     the path: it exits 0 and writes nothing, with no warning. If the app's monolithic cache (`app/`) were
 *     visible while building a reload delta for the same module, the delta would never be produced and the
 *     build would still look successful. That is why [IosCachePurpose.RELOAD] resolves to `reload/` +
 *     `deps/` and never includes `app/`.
 */
public enum class IosCachePurpose {
  /** Building the dependency closure's caches. Output and input are the same directory. */
  DEPS,

  /** Building the app's own module as one monolithic cache, reading the closure. */
  APP,

  /** Building a per-file reload delta. `app/` must not be visible; see the class doc. */
  RELOAD,

  /** Linking the app framework. Reads both `app/` and `deps/`; produces no cache. */
  LINK,

  /**
   * Building a per-file reload delta out of a resident unit klib. `app/` is visible here, which the no-op rule
   * forbids for the module's own klib: the unit is `<module>$hsunit`, never the module, so no cache of its
   * name can be on the path, and it depends on the module, whose cache konanc must then find.
   */
  UNIT_RELOAD,
}

/**
 * Resolves the three cache directories under [root] and composes the `konanc` cache
 * arguments for each [IosCachePurpose].
 */
public data class IosDynamicCacheLayout(
  val root: File,
  /**
   * A stand-in for `<root>/deps` on every path this layout composes, or `null` for the ordinary shape.
   *
   * Used by a leaf module building its delta inside the app module's topology. The leaf's own klib is a
   * dependency there, so its monolithic cache sits in the app's `deps/`, and rule 2 of the class doc applies:
   * `-Xadd-cache` for that library would exit 0 and write nothing. Hiding the directory is not an option,
   * because it also holds every other cache the leaf needs.
   *
   * So the borrower passes a view: a directory of symlinks to `deps/` minus its own cache
   * ([prepareIosBorrowedDepsView]). Nothing under the lender's tree is moved, renamed or deleted, and a
   * symlink preserves the basename, which is all [IosCacheRelocation] rewrites against.
   */
  val depsView: File? = null,
  /**
   * A stand-in for `<root>/reload`, the write target of [IosCachePurpose.RELOAD] and
   * [IosCachePurpose.UNIT_RELOAD], or `null` for the ordinary shape. Used by the resident warm-up, which builds
   * a throwaway per-file cache against the real `app/` and `deps/` and must not write where a save builds its
   * delta. A real directory, never a symlink tree: a recursive delete would follow a link into the caches it
   * points at ([prepareIosBorrowedDepsView] explains).
   */
  val reloadView: File? = null,
) {

  public val deps: File get() = depsView ?: File(root, DEPS_DIR)
  public val app: File get() = File(root, APP_DIR)
  public val reload: File get() = reloadView ?: File(root, RELOAD_DIR)

  /**
   * The cache directories for [purpose], in `konanc` order: the write target first, read-only inputs after.
   * [IosCachePurpose.LINK] produces nothing, so its first entry is the app cache it consumes.
   */
  public fun directories(purpose: IosCachePurpose): List<File> = when (purpose) {
    IosCachePurpose.DEPS -> listOf(deps)
    IosCachePurpose.APP -> listOf(app, deps)
    // `app` is deliberately absent; see the -Xadd-cache no-op rule on the class doc.
    IosCachePurpose.RELOAD -> listOf(reload, deps)
    IosCachePurpose.LINK -> listOf(app, deps)
    IosCachePurpose.UNIT_RELOAD -> listOf(reload, app, deps)
  }

  /** [directories] rendered as `-Xcache-directory=` arguments. */
  public fun cacheDirectoryArgs(purpose: IosCachePurpose): List<String> =
    directories(purpose).map { "$CACHE_DIRECTORY_FLAG${it.path}" }

  /** The directory `konanc` writes a produced cache into for [purpose]. */
  public fun writeDirectory(purpose: IosCachePurpose): File = directories(purpose).first()

  /**
   * `konanc` names a monolithic cache `<uniqueName>-cache` and a per-file cache
   * `<uniqueName>-per-file-cache`. A per-file cache is a *directory* of one sub-cache
   * (one real dylib) per Kotlin source file.
   */
  public fun cacheDirectoryName(uniqueName: String, perFile: Boolean): String =
    uniqueName + if (perFile) PER_FILE_SUFFIX else CACHE_SUFFIX

  /**
   * The first directory on [purpose]'s path that already holds a cache for [uniqueName], or `null` when none
   * does. A non-null result means a `-Xadd-cache` for that library would silently do nothing.
   */
  public fun existingCacheFor(
    uniqueName: String,
    purpose: IosCachePurpose,
    perFile: Boolean = false,
  ): File? = directories(purpose)
    .map { File(it, cacheDirectoryName(uniqueName, perFile)) }
    .firstOrNull { it.isDirectory && (it.list()?.isNotEmpty() == true) }

  /**
   * Fails fast with the real diagnosis instead of letting a `-Xadd-cache` no-op look like a successful build
   * that produced no artifact.
   */
  public fun requireAddCacheWillRun(
    uniqueName: String,
    purpose: IosCachePurpose,
    perFile: Boolean = false,
  ) {
    val clash = existingCacheFor(uniqueName, purpose, perFile) ?: return
    error(
      "HotSwan iOS: -Xadd-cache for '$uniqueName' would SILENTLY NO-OP (rc=0, no output) " +
        "because a cache for it is already visible at ${clash.path} on the $purpose cache " +
        "path. Clear that directory, or keep the app's own monolithic cache off the reload " +
        "build's path.",
    )
  }

  /** Creates the directories this [purpose] needs, and returns the write target. */
  public fun prepare(purpose: IosCachePurpose): File {
    directories(purpose).forEach { it.mkdirs() }
    return writeDirectory(purpose)
  }

  public companion object {
    public const val DEPS_DIR: String = "deps"
    public const val APP_DIR: String = "app"
    public const val RELOAD_DIR: String = "reload"
    public const val CACHE_SUFFIX: String = "-cache"
    public const val PER_FILE_SUFFIX: String = "-per-file-cache"
    public const val CACHE_DIRECTORY_FLAG: String = "-Xcache-directory="

    /**
     * The `konanc` prelude that produces a dynamic cache for [klib].
     *
     * `-p dynamic_cache` is the only mechanism that yields default-visibility external `kfun:`/`kclass:`
     * symbols. A static cache emits `.private_extern`, which `ld` demotes to local and no linker flag can
     * re-export, which is why the framework shape changed rather than the link flags.
     *
     * @param fileToCache a path as the klib records it, not a path on disk. For a reload delta that is
     *   [IosDeltaEntry.KLIB_FILE_PATH], the plugin-generated entry file that carries the edited body.
     *   Kotlin/Native matches it by exact string equality; see [IosDeltaEntry] for why the entry file and not
     *   the edited `.kt` is named.
     */
    public fun addCacheArgs(
      layout: IosDynamicCacheLayout,
      purpose: IosCachePurpose,
      klib: File,
      perFile: Boolean = false,
      fileToCache: String? = null,
    ): List<String> = buildList {
      add("-p")
      add("dynamic_cache")
      add("-Xadd-cache=${klib.path}")
      addAll(layout.cacheDirectoryArgs(purpose))
      if (perFile) add("-Xmake-per-file-cache")
      if (fileToCache != null) add("-Xfile-to-cache=$fileToCache")
    }
  }
}
