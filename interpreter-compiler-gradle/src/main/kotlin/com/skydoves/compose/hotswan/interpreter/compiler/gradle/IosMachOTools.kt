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

/** A finished external process: its exit code and its merged output. */
internal data class ToolResult(val exitCode: Int, val output: String) {
  val succeeded: Boolean get() = exitCode == 0
}

/**
 * The Mach-O toolbox the dynamic-cache topology needs: `otool` to read an image, and the
 * `install_name_tool` / `codesign` pair to relocate and re-seal one.
 *
 * Relocation is applied to the packaged bundle and to every reload delta. Skipping it on a delta does
 * not degrade gracefully: it loads a second copy of the whole Kotlin world and kills the process.
 */
internal object IosMachOTools {

  fun run(command: List<String>, workingDirectory: File? = null): ToolResult {
    val process = ProcessBuilder(command)
      .redirectErrorStream(true)
      .also { builder -> workingDirectory?.let { builder.directory(it) } }
      .start()
    val output = process.inputStream.bufferedReader().readText()
    return ToolResult(process.waitFor(), output)
  }

  /** [run], but the caller gets a diagnosis instead of a silent failure. */
  fun check(command: List<String>, what: String): String {
    val result = run(command)
    check(result.succeeded) {
      "HotSwan iOS: $what failed (exit ${result.exitCode}): ${result.output.takeLast(4000)}"
    }
    return result.output
  }

  /** The `LC_ID_DYLIB` and `LC_LOAD_DYLIB` values of [file], as [IosCacheRelocation] models them. */
  fun readImage(file: File): IosCacheRelocation.MachOImage {
    val installName = run(listOf("otool", "-D", file.path)).output
      .lines().map { it.trim() }.filter { it.isNotEmpty() }
      .drop(1).firstOrNull()
    val loadCommands = run(listOf("otool", "-L", file.path)).output
      .lines().drop(1)
      .map { it.trim().substringBefore(" (compatibility") }
      .filter { it.isNotEmpty() }
    return IosCacheRelocation.MachOImage(file.path, installName, loadCommands)
  }

  fun sign(file: File, identity: String = "-") {
    check(listOf("codesign", "--force", "--sign", identity, file.path), "codesign ${file.name}")
  }

  /**
   * Relocates a delivered reload framework the same way the delta tier relocates a delta.
   *
   * Only a shared-world link (`hotswan.iosSharedWorldReload`) gives the reload framework absolute cache
   * references, so with that switch off [cacheNames] matches nothing and this returns 0. The gate is the
   * artifact, not the flag: any build-directory reference is caught here regardless of how it got in.
   *
   * Skipping this for a shared-world framework makes `dyld` map a second copy of the cache closure beside
   * the app bundle's, and the app crashes initialising a companion object that exists twice.
   *
   * [binaryName] is kept as its own identity for the same reason the app framework is in the packaging
   * step: a reload framework ships as `@rpath/<name>.framework/<name>` and is not a cache dylib.
   *
   * @param bundle the staged `.framework` directory, before the atomic move onto the published name.
   * @param binaryName the Mach-O inside it. This is the reload base name, not [bundle]'s name (the staging
   *   directory is prefixed, so deriving it from the bundle would read the wrong file and return 0).
   * @return how many cache references were relocated; 0 means there was nothing to relocate.
   */
  fun relocateDeliveredFramework(
    bundle: File,
    binaryName: String,
    cacheNames: Set<String>,
    subdir: String = IosCacheRelocation.DEFAULT_SUBDIR,
  ): Int {
    if (cacheNames.isEmpty()) return 0
    val binary = File(bundle, binaryName)
    if (!binary.isFile) return 0
    // Count references before the rewrite: [relocate] returns the number of `install_name_tool`
    // invocations, which is always 1 for a single image.
    val references = IosCacheRelocation.residualBuildDirectoryReferences(readImage(binary), cacheNames)
    if (references.isEmpty()) return 0
    relocate(
      images = listOf(binary),
      cacheBasenames = cacheNames,
      subdir = subdir,
      keepsOwnIdentity = setOf(binaryName),
    )
    // The rewrite invalidates the signature, exactly as it does for a delta.
    sign(binary)
    return references.size
  }

  /**
   * Rewrite every absolute cache reference in [images] to `@rpath/<subdir>/<basename>` and assert
   * that none survived.
   *
   * @return how many `install_name_tool` invocations ran.
   */
  fun relocate(
    images: List<File>,
    cacheBasenames: Set<String>,
    subdir: String,
    keepsOwnIdentity: Set<String> = emptySet(),
  ): Int {
    val calls = IosCacheRelocation.relocateAll(
      images = images.map(::readImage),
      cacheBasenames = cacheBasenames,
      subdir = subdir,
      keepsOwnIdentity = keepsOwnIdentity,
    )
    calls.forEach { check(it.commandLine(), "install_name_tool on ${File(it.image).name}") }
    val residual = images.flatMap { image ->
      IosCacheRelocation.residualBuildDirectoryReferences(readImage(image), cacheBasenames)
        .map { image.name to it }
    }
    check(residual.isEmpty()) {
      "HotSwan iOS: ${residual.size} reference(s) still point at a build directory after " +
        "relocation, so a SECOND copy of the Kotlin world would load at runtime. " +
        "First: ${residual.first()}"
    }
    return calls.size
  }
}
