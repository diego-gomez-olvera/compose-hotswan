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

/**
 * Rewrites a Kotlin/Native dynamic-cache closure so it can ship inside an `.app` bundle.
 *
 * A `-p dynamic_cache` dylib bakes its absolute build path as its `install_name`, and every consumer
 * (the app framework, the other cache dylibs, every reload delta) records that path in `LC_LOAD_DYLIB`.
 * Without a rewrite the installed app keeps loading the developer's build directory. When a reload delta
 * is not relocated while the bundle is, `dlopen` maps a second copy of the whole Kotlin world and the
 * process dies at the first call into it, so every shipped delta must be relocated, not just the package.
 *
 * The rewritten reference is `@rpath/<subdir>/<basename>`, which resolves through the
 * `@executable_path/Frameworks` `LC_RPATH` that `konanc` already emits into every cache dylib, the
 * framework and each delta, so no `-add_rpath` is needed. The new paths are shorter than the absolute
 * paths they replace, so `-headerpad_max_install_names` is not needed either.
 */
public object IosCacheRelocation {

  /** Where the relocated cache dylibs live, relative to `<App>.app/Frameworks`. */
  public const val DEFAULT_SUBDIR: String = "hotswan-caches"

  /** A dynamic-loader path that is already relative and must be left alone. */
  private val LOADER_RELATIVE_PREFIXES = listOf("@rpath", "@loader_path", "@executable_path")

  /**
   * One Mach-O image as `otool` reports it.
   *
   * @param path the file to rewrite.
   * @param installName the `LC_ID_DYLIB` value (`otool -D`), or `null` for an executable.
   * @param loadCommands the `LC_LOAD_DYLIB` values (`otool -L`, excluding the leading
   *   self-reference line).
   */
  public data class MachOImage(
    val path: String,
    val installName: String?,
    val loadCommands: List<String>,
  )

  /** A single `install_name_tool` invocation: [arguments] followed by the image path. */
  public data class InstallNameToolCall(val arguments: List<String>, val image: String) {
    public fun commandLine(tool: String = "install_name_tool"): List<String> =
      listOf(tool) + arguments + image
  }

  /** The `@rpath` form a relocated cache dylib is referenced by. */
  public fun rpathReference(basename: String, subdir: String = DEFAULT_SUBDIR): String =
    "@rpath/$subdir/$basename"

  private fun isAbsoluteBuildPath(path: String): Boolean =
    path.startsWith("/") && LOADER_RELATIVE_PREFIXES.none { path.startsWith(it) }

  private fun basenameOf(path: String): String = path.substringAfterLast('/')

  /**
   * The rewrite for one [image], or `null` when nothing has to change. Callers must not exec a no-op
   * `install_name_tool`, which would still invalidate the signature.
   *
   * @param cacheBasenames every dylib file name in the relocated closure.
   * @param rewriteInstallName `false` for an image that keeps its own identity (the app
   *   framework already ships as `@rpath/shared.framework/shared`).
   */
  public fun relocate(
    image: MachOImage,
    cacheBasenames: Set<String>,
    subdir: String = DEFAULT_SUBDIR,
    rewriteInstallName: Boolean = true,
  ): InstallNameToolCall? {
    val args = mutableListOf<String>()
    if (rewriteInstallName && image.installName != null) {
      val target = rpathReference(basenameOf(image.path), subdir)
      if (image.installName != target) {
        args += listOf("-id", target)
      }
    }
    for (load in image.loadCommands) {
      if (!isAbsoluteBuildPath(load)) continue
      val base = basenameOf(load)
      if (base !in cacheBasenames) continue
      // the self-reference is carried by LC_ID_DYLIB and handled by -id above
      if (base == basenameOf(image.path)) continue
      args += listOf("-change", load, rpathReference(base, subdir))
    }
    return if (args.isEmpty()) null else InstallNameToolCall(args, image.path)
  }

  /** [relocate] over a whole closure, dropping the images that need no change. */
  public fun relocateAll(
    images: List<MachOImage>,
    cacheBasenames: Set<String>,
    subdir: String = DEFAULT_SUBDIR,
    keepsOwnIdentity: Set<String> = emptySet(),
  ): List<InstallNameToolCall> = images.mapNotNull { image ->
    relocate(
      image = image,
      cacheBasenames = cacheBasenames,
      subdir = subdir,
      rewriteInstallName = basenameOf(image.path) !in keepsOwnIdentity,
    )
  }

  /**
   * Every reference in [image] that still points at a build directory instead of the bundle. The
   * packaging step asserts this is empty; a non-empty result means a second Kotlin world would load.
   */
  public fun residualBuildDirectoryReferences(
    image: MachOImage,
    cacheBasenames: Set<String>,
  ): List<String> = (listOfNotNull(image.installName) + image.loadCommands)
    .filter { isAbsoluteBuildPath(it) && basenameOf(it) in cacheBasenames }
}
