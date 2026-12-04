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
 * The `konanc` command lines the iOS dynamic-cache topology is built from, produced here so they can be
 * asserted without a Kotlin/Native toolchain:
 *
 *  - [dynamicCacheArguments]: `-p dynamic_cache`, once per closure library into `deps/`, once for the app's
 *    own module into `app/`, and once per edited source file into `reload/`.
 *  - [frameworkLinkArguments]: the app framework, linked dynamic and consuming the app's own module from
 *    `app/` instead of compiling it in with `-Xinclude=`.
 *
 * Two rules are encoded here, because breaking either produces a successful build with no artifact or a
 * bundle that dies at the first call:
 *
 *  1. The write target is the first `-Xcache-directory` (see [IosDynamicCacheLayout]).
 *  2. A library's own cinterop archives must be linked into its dynamic cache, and a klib carrying exactly
 *     one archive needs `-force_load`: its members are referenced from other images, so ordinary archive
 *     semantics drop them. A multi-archive klib (skiko ships many overlapping Skia archives) must not be
 *     force-loaded, or `ld` reports tens of thousands of duplicate symbols.
 */
public object IosKonanInvocation {

  /** `konanc`, relative to a Kotlin/Native distribution root. */
  public fun konanCompiler(konanHome: File): File = File(konanHome, "bin/konanc")

  /**
   * The `-target` value for a Gradle native target name: `iosSimulatorArm64` becomes `ios_simulator_arm64`.
   * Kotlin/Native's own target ids are the snake_case form of the Gradle preset names.
   */
  public fun konanTargetName(gradleTargetName: String): String = gradleTargetName
    .replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), "_")
    .lowercase()

  /**
   * A dynamic cache's own cinterop archives, as `-linker-option` arguments. See the class doc for why only
   * the single-archive case uses `-force_load`.
   */
  public fun archiveLinkerArguments(archives: List<File>): List<String> = archives.flatMap {
    listOf("-linker-option", if (archives.size == 1) "-Wl,-force_load,${it.path}" else it.path)
  }

  /**
   * The `-p dynamic_cache` command line for one library.
   *
   * @param uniqueName the library's `unique_name`; its transitive `-l` closure is taken from [closure]
   *   because `CachedBitcodeDependenciesComputer` walks the whole reachable graph.
   * @param stubFrameworkDir the generated empty host-framework stubs. A cinterop klib's
   *   `linkerOpts=-framework X` is only resolved at the final link under static caches; a dynamic cache links
   *   now, so `X` has to be findable.
   * @param fileToCache set for a reload delta: with [perFile], the one klib-recorded file path to rebuild,
   *   which is [IosDeltaEntry.KLIB_FILE_PATH] and not the edited source file. See [IosDeltaEntry].
   */
  public fun dynamicCacheArguments(
    konanHome: File,
    target: String,
    layout: IosDynamicCacheLayout,
    purpose: IosCachePurpose,
    klib: File,
    uniqueName: String,
    closure: IosKlibClosure,
    includedArchives: List<File> = emptyList(),
    stubFrameworkDir: File? = null,
    perFile: Boolean = false,
    fileToCache: String? = null,
    backendThreads: Int? = null,
    extraArguments: List<String> = emptyList(),
  ): List<String> = buildList {
    add(konanCompiler(konanHome).path)
    addAll(IosDynamicCacheLayout.addCacheArgs(layout, purpose, klib, perFile, fileToCache))
    add("-target")
    add(target)
    add("-g")
    if (backendThreads != null) add("-Xbackend-threads=$backendThreads")
    addAll(UNDEFINED_DYNAMIC_LOOKUP)
    if (stubFrameworkDir != null) {
      add("-linker-option")
      add("-F${stubFrameworkDir.path}")
    }
    addAll(archiveLinkerArguments(includedArchives))
    addAll(closure.libraryArgumentsOf(uniqueName))
    addAll(extraArguments)
  }

  /**
   * The framework link in the dynamic-cache topology.
   *
   * Two differences from what KGP emits, both required:
   *  - the app's own module arrives as an ordinary `-library` consumed from `app/`, not as `-Xinclude=`.
   *    Compiling it in would put a second copy of the module in the process as soon as a reload delta bound
   *    to the cached one, with duplicate ObjC classes and the wrong instances.
   *  - there is no `-Xstatic-framework`. The framework has to be a real dylib that loads the cache closure
   *    through `LC_LOAD_DYLIB`, which also shrinks the app's own debug dylib considerably.
   *
   * Platform klibs are deliberately not passed: `konanc` adds the distribution's default libraries itself,
   * as it does under KGP's own link.
   *
   * @param placeholderSource a source file to compile: `-produce framework` needs a module of its own once
   *   the app module is no longer `-Xinclude`d.
   */
  public fun frameworkLinkArguments(
    konanHome: File,
    target: String,
    layout: IosDynamicCacheLayout,
    outputFramework: File,
    closure: IosKlibClosure,
    appKlib: File,
    exportedKlibs: List<File> = emptyList(),
    stubFrameworkDir: File? = null,
    placeholderSource: File,
    backendThreads: Int? = null,
    extraArguments: List<String> = emptyList(),
  ): List<String> = buildList {
    add(konanCompiler(konanHome).path)
    add("-produce")
    add("framework")
    add("-target")
    add(target)
    add("-output")
    add(outputFramework.path)
    add("-g")
    add("-enable-assertions")
    add("-no-endorsed-libs")
    add("-nostdlib")
    if (backendThreads != null) add("-Xbackend-threads=$backendThreads")
    for (name in closure.nodes.keys.filterNot { IosKlibClosure.isPlatformLibrary(it) }) {
      add("-library")
      add(closure.nodes.getValue(name).file.path)
    }
    add("-library")
    add(appKlib.path)
    add("-Xexport-library=${appKlib.path}")
    exportedKlibs.forEach { add("-Xexport-library=${it.path}") }
    addAll(layout.cacheDirectoryArgs(IosCachePurpose.LINK))
    if (stubFrameworkDir != null) {
      add("-linker-option")
      add("-F${stubFrameworkDir.path}")
    }
    addAll(UNDEFINED_DYNAMIC_LOOKUP)
    addAll(extraArguments)
    add(placeholderSource.path)
  }

  /**
   * The extra `konanc` arguments that put the reload framework in the delta tier's Kotlin world.
   *
   * The reload framework is KGP's own `-produce framework` link with no cache arguments, so it carries its
   * own copy of every dependency, including its own `HotSwanBlocks`, while the app's framework binds the one
   * in the shared `libinterpreter-runtime-compose-cache.dylib` that reload deltas bind into. Two registries,
   * one rendering and one not, is why a delta after a warm restart can only be refused (see
   * `HotSwanReloadContainerViewController.warmRestarted` in the `hotswan-ios` build). Reading the same
   * `deps/` caches makes `HotSwanBlocks` one object again.
   *
   * `deps/` alone, deliberately neither [IosCachePurpose.LINK] nor [IosCachePurpose.RELOAD]:
   *  - not LINK (`app/` then `deps/`): this link keeps KGP's `-Xinclude` of the app module, so naming
   *    `app/` too would put that module on the path twice.
   *  - not RELOAD (`reload/` then `deps/`): a purpose's first directory is the write target, and this link
   *    must produce no cache.
   * A read-only single entry has no write target, so the flag is composed directly.
   *
   * Producing these arguments is not sufficient to lift the supersession latch. With one shared registry
   * the swapped-in image inherits the previous world's installed blocks and renders them over its own
   * freshly compiled bodies, and `Interpreter`'s literal overlay is a second per-image object this link
   * would also make shared, with no clear at all. Both must be reset on the device; see
   * `InterpreterCompilerGradlePlugin.iosSharedWorldReloadEnabled` for why the wiring stays opt-in.
   */
  public fun reloadFrameworkExtraArguments(layout: IosDynamicCacheLayout): List<String> =
    listOf(IosDynamicCacheLayout.CACHE_DIRECTORY_FLAG + layout.deps.path)

  /** The placeholder module the framework link compiles in place of the (cached) app module. */
  public const val PLACEHOLDER_SOURCE_TEXT: String = "package hotswan.shim\n"

  /**
   * Leaves host-framework and cross-cache symbols to dyld's flat namespace. A dynamic cache links before the
   * image that supplies its cinterop archives exists, so its undefined symbols cannot be resolved at
   * cache-build time.
   */
  private val UNDEFINED_DYNAMIC_LOOKUP =
    listOf("-linker-option", "-Wl,-undefined,dynamic_lookup")
}
