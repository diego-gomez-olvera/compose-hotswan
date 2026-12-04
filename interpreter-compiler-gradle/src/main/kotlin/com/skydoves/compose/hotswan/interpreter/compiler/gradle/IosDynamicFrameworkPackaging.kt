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
 * The message that tells a developer how the iOS delta tier is controlled, naming the one channel that reaches every
 * invocation.
 *
 * Three invocations must agree before a delta can be built and loaded: the IDE's own reload, Xcode's `Compile Kotlin`
 * build phase, and any CLI build.
 *  - `-PhotswanIosDynamicCache=…` reaches only the command it is typed on. The IDE's `-P` vocabulary is BaseName /
 *    Udid / BundleId / DevicePort, and Xcode's script phase passes no `-P` of its own.
 *  - `ORG_GRADLE_PROJECT_hotswanIosDynamicCache=…` reaches Xcode (its phase inherits the shell's environment) and a CLI
 *    shell, but Android Studio's process environment carries no `ORG_GRADLE_PROJECT_*`.
 *  - `hotswanIosDynamicCache=…` in the project's `gradle.properties` is read by every Gradle invocation of the project,
 *    whoever started it; it is the only one that reaches all three.
 *
 * So every message names `gradle.properties`, and mentions `-P` only as a one-off.
 */
internal const val IOS_DYNAMIC_CACHE_SETUP_SENTENCE: String =
  "The topology is ON by default for iOS-simulator debug builds, so there are only two ways it is not " +
    "in this build: something set `hotswanIosDynamicCache=false` (a `-P` on this one command counts, and " +
    "so does a line in gradle.properties), or Xcode has not yet linked the app against the dynamic " +
    "framework — build once more and it will. If you do set the property, set it in gradle.properties: " +
    "that one line is read by every build of the project (the IDE's reload, Xcode's Compile Kotlin build " +
    "phase and the command line alike), while `-P` reaches only the single command you type it on and " +
    "the IDE cannot pass it at all."

/**
 * What the dynamic-cache topology changes about `.app` packaging.
 *
 * Without it the Kotlin framework is static: an `ar` archive that Xcode absorbs into the app's debug dylib, leaving
 * `<App>.app/Frameworks` empty. In the dynamic-cache topology the framework is a small real dynamic framework, and the
 * Kotlin code it used to contain ships beside it as the cache closure. The debug bundle therefore grows, and the Xcode
 * target gains an embed-and-sign step. `isStatic = false` makes Kotlin's own `embedAndSignAppleFrameworkForXcode` do
 * the framework half; the cache closure is extra and is what this plan describes.
 *
 * Signing order matters: nested code must be signed before the bundle that contains it, and an image re-linked outside
 * Xcode is unsigned, which `dyld` rejects with "Trying to load an unsigned library" before the app reaches `main`.
 */
public object IosDynamicFrameworkPackaging {

  /** A file copy the packaging step must perform, source to destination. */
  public data class Copy(val from: File, val to: File)

  /**
   * @param copies every file to place inside the bundle, in order.
   * @param signOrder every path to `codesign --force --sign -`, nested code first.
   * @param cacheImageCount how many cache dylibs ship.
   * @param cacheBytes their total size.
   */
  public data class PackagingPlan(
    val copies: List<Copy>,
    val signOrder: List<File>,
    val cacheImageCount: Int,
    val cacheBytes: Long,
  )

  /** Directories a framework carries for compilation but must not ship inside a bundle. */
  public val STRIPPED_FROM_EMBEDDED_FRAMEWORK: List<String> = listOf("Headers", "Modules")

  public fun frameworksDir(appBundle: File): File = File(appBundle, "Frameworks")

  /**
   * Why this Xcode build is not one the simulator dynamic-cache topology applies to, or `null` when it is (and also
   * when this is not an Xcode build at all, the CLI case the caller answers with `-PhotswanIosAppBundle`).
   *
   * A skip, never a refusal: the step is reached automatically from Xcode's single Gradle hook
   * (`embedAndSignAppleFrameworkForXcode`), which serves every destination and configuration, so a device or Release
   * build would otherwise fail on a step that is not for it. Enabling the tier may make a save faster, never a build
   * red.
   *
   * Decided by Xcode's own `PLATFORM_NAME`/`SDK_NAME` (`iphonesimulator…`) and `CONFIGURATION` (`Debug`), both exported
   * to every build phase.
   */
  public fun xcodePackagingSkipReason(environment: Map<String, String>): String? {
    if (environment["WRAPPER_NAME"].isNullOrBlank()) return null // not an Xcode build at all
    val platform = sequenceOf("PLATFORM_NAME", "SDK_NAME")
      .mapNotNull { environment[it]?.takeIf(String::isNotBlank) }
      .firstOrNull()
      ?: return "Xcode named no PLATFORM_NAME or SDK_NAME, so it cannot be shown that this build is for " +
        "the iOS simulator — the only destination the dynamic-cache topology is built for"
    if (!platform.contains("simulator", ignoreCase = true)) {
      return "this Xcode build is for `$platform`, and the dynamic-cache topology is registered for the " +
        "iOS SIMULATOR only — a device build keeps its ordinary static framework"
    }
    val configuration = environment["CONFIGURATION"]?.takeIf { it.isNotBlank() }
    if (configuration != null && !configuration.equals("Debug", ignoreCase = true)) {
      return "this Xcode build is `$configuration`, and the dynamic-cache topology is registered for " +
        "Debug only"
    }
    return null
  }

  /**
   * Whether the developer requested the packaging step by name, as opposed to reaching it as a finalizer.
   *
   * With no `.app` resolvable the two cases need opposite answers. Someone who types
   * `hotswanIosDynamicCachePackage<Target>` is owed the failure that names `-PhotswanIosAppBundle`; a build that
   * reached this task through the `embedAndSignAppleFrameworkForXcode` finalizer never asked to package anything, and
   * failing it would break every non-Xcode driver of that task (for example IntelliJ's KMP plugin, which runs the iOS
   * app through that task without Xcode's environment). A skip keeps that build green and costs only the delta tier for
   * that build.
   *
   * Matches a bare name and a fully qualified path (`:shared:hotswanIosDynamicCachePackage…`) alike, like
   * [iosPreBuildSnapshotRequested].
   */
  public fun packageTaskRequestedByName(
    requestedTaskNames: List<String>,
    taskName: String,
  ): Boolean = requestedTaskNames.any {
    val name = it.trim()
    name == taskName || name.endsWith(":$taskName")
  }

  /**
   * The `.app` Xcode is building right now, read from the environment it hands its script phases, or `null` when not
   * running under Xcode.
   *
   * This removes `-PhotswanIosAppBundle` from the developer's job. Xcode exports `BUILT_PRODUCTS_DIR` (where the
   * products of this configuration land) and `WRAPPER_NAME` (`MyApp.app`) to every build phase, and the `Compile
   * Kotlin` phase invokes Gradle as a child process, so a task run from it inherits both. `TARGET_BUILD_DIR` is the
   * fallback for the older variable set.
   *
   * Deliberately does not require the directory to exist: the Gradle phase runs first, so on a clean build the `.app`
   * is created by later phases, as with KGP's own `embedAndSignAppleFrameworkForXcode`, which embeds into this
   * directory from the same phase.
   */
  public fun xcodeAppBundleOrNull(environment: Map<String, String>): File? {
    val wrapper = environment["WRAPPER_NAME"]?.takeIf { it.isNotBlank() } ?: return null
    val products = sequenceOf("BUILT_PRODUCTS_DIR", "TARGET_BUILD_DIR")
      .mapNotNull { environment[it]?.takeIf(String::isNotBlank) }
      .firstOrNull() ?: return null
    return File(products, wrapper)
  }

  public fun cacheDir(appBundle: File, subdir: String = IosCacheRelocation.DEFAULT_SUBDIR): File =
    File(frameworksDir(appBundle), subdir)

  /**
   * The embed plan for one dynamic framework plus its cache closure.
   *
   * @param appDebugDylib Xcode 26 splits an app into a thin launcher plus `<App>.debug.dylib`;
   *   when that dylib is re-linked against the dynamic framework it must be re-signed, and
   *   signing the bundle alone does not do it.
   */
  public fun plan(
    appBundle: File,
    frameworkDir: File,
    cacheDylibs: List<File>,
    appDebugDylib: File? = null,
    subdir: String = IosCacheRelocation.DEFAULT_SUBDIR,
  ): PackagingPlan {
    val frameworks = frameworksDir(appBundle)
    val embeddedFramework = File(frameworks, frameworkDir.name)
    val caches = cacheDir(appBundle, subdir)

    val copies = buildList {
      add(Copy(frameworkDir, embeddedFramework))
      cacheDylibs.sortedBy { it.name }.forEach { add(Copy(it, File(caches, it.name))) }
    }
    val signOrder = buildList {
      // Nested code first: cache dylibs, then the framework, then the app's own dylib, then the bundle seal.
      cacheDylibs.sortedBy { it.name }.forEach { add(File(caches, it.name)) }
      add(embeddedFramework)
      if (appDebugDylib != null) add(appDebugDylib)
      add(appBundle)
    }
    return PackagingPlan(
      copies = copies,
      signOrder = signOrder,
      cacheImageCount = cacheDylibs.size,
      cacheBytes = cacheDylibs.sumOf { if (it.isFile) it.length() else 0L },
    )
  }

  /**
   * The cache dylibs of a [IosDynamicCacheLayout]: every `.dylib` that sits directly in a
   * `bin` directory under `deps/` or `app/`, excluding the `.dSYM` bundles beside them.
   */
  public fun cacheDylibsOf(layout: IosDynamicCacheLayout): List<File> =
    listOf(layout.deps, layout.app)
      .filter { it.isDirectory }
      .flatMap { root -> root.walkTopDown().filter { isCacheDylib(it) }.toList() }
      .sortedBy { it.name }

  /**
   * The binaries of the generated host-framework stubs under [stubFrameworkDir]: one `<X>.framework/<X>` per host
   * framework a cinterop klib references.
   *
   * These have to ship too. A dynamic cache links immediately, so a klib carrying `linkerOpts=-framework X` binds
   * against the stub at cache-build time and records its absolute build path in `LC_LOAD_DYLIB`, and the bundle would
   * only run on the machine that built it. Treating the stub binaries as part of the relocated closure fixes that with
   * no special case: they are copied, rewritten and signed like a cache dylib.
   */
  public fun stubBinariesOf(stubFrameworkDir: File?): List<File> = stubFrameworkDir
    ?.listFiles().orEmpty()
    .filter { it.isDirectory && it.name.endsWith(".framework") }
    .mapNotNull { File(it, it.name.removeSuffix(".framework")).takeIf(File::isFile) }
    .sortedBy { it.name }

  /**
   * The `<App>.debug.dylib` Xcode splits an app into, or `null` for a single-binary bundle. Found rather than
   * configured: that dylib is re-linked against the dynamic framework outside Xcode's own signing phase, and `dyld`
   * refuses an unsigned library.
   */
  public fun debugDylibOf(appBundle: File): File? = appBundle.listFiles().orEmpty()
    .filter { it.isFile && it.name.endsWith(DEBUG_DYLIB_SUFFIX) }
    .minByOrNull { it.name }

  private const val DEBUG_DYLIB_SUFFIX = ".debug.dylib"

  /**
   * Why this bundle can never load a delta, or `null` when it can.
   *
   * Packaging the closure into a bundle whose app binary absorbed the Kotlin world produces a bundle that looks
   * correct: the dynamic framework is embedded, the caches are relocated, nothing points at a build directory. Every
   * delta then fails on the device with `symbol not found in flat namespace`, because the app-module symbols a delta
   * imports live in the static copy inside the app binary, not in any image `dlopen` can reach. This happens when Xcode
   * linked KGP's static framework (the topology was off for that Xcode build), leaving no `@rpath` load command for the
   * framework.
   *
   * The load commands are the reliable witness: they are what `dyld` will do, decided at Xcode's link time. Size is
   * not, and neither is the embedded framework, since this task is what puts it there. Pure.
   */
  public fun staticallyLinkedBundleRefusal(
    appBinaryLoadCommands: List<String>,
    frameworkDirectoryName: String,
  ): String? {
    val binary = frameworkDirectoryName.removeSuffix(".framework")
    val expected = "@rpath/$frameworkDirectoryName/$binary"
    if (appBinaryLoadCommands.any { it == expected }) return null
    return "the app binary does not load $expected, so it has the Kotlin code linked into it " +
      "statically. Packaging the cache closure into it would succeed and every reload delta would " +
      "still fail on the device with `symbol not found in flat namespace`, because the symbols a " +
      "delta imports would live in the app binary rather than in an image dlopen can reach. " +
      "$IOS_DYNAMIC_CACHE_SETUP_SENTENCE Then build the app again, so Xcode links against the " +
      "dynamic framework."
  }

  /**
   * The causal half of the question [staticallyLinkedBundleRefusal] asks, or `null` when the framework is one Xcode
   * will link dynamically.
   *
   * [staticallyLinkedBundleRefusal] reads the finished app binary's load commands, available only after Xcode's link.
   * Xcode's Gradle hook runs before Sources / Frameworks / Embed Frameworks, so when this task runs automatically the
   * app binary does not exist yet. So this asks about what causes the outcome, the framework binary handed to Xcode: a
   * `-produce framework` dynamic image is `MH_DYLIB` and the linker records `@rpath/<Name>.framework/<Name>` against
   * it; a static framework is an `ar` archive (`!<arch>`) the linker absorbs into the app binary.
   *
   * Fails closed: anything that is neither a 64-bit Mach-O dylib nor a recognisable archive is refused, because "cannot
   * tell" must not package a closure that may never resolve. A fat archive (`CA FE BA BE`) is refused too: `konanc`
   * emits a single-architecture image, so a fat one was built by something else.
   *
   * @param header the first 16 bytes of the framework's binary, or fewer if it is shorter.
   */
  public fun nonDynamicFrameworkRefusal(header: ByteArray, frameworkDirectoryName: String): String? {
    val binary = frameworkDirectoryName.removeSuffix(".framework")
    val prefix = "$frameworkDirectoryName/$binary is not a dynamic framework — "
    val remedy = "so Xcode would link its Kotlin code INTO the app binary, and every reload delta would " +
      "then fail on the device with `symbol not found in flat namespace`. $IOS_DYNAMIC_CACHE_SETUP_SENTENCE"
    if (header.size >= AR_MAGIC.size && header.copyOf(AR_MAGIC.size).contentEquals(AR_MAGIC)) {
      return prefix + "it is a static `ar` archive, $remedy"
    }
    if (header.size < MACH_O_HEADER_BYTES || !header.copyOf(4).contentEquals(MACH_O_64_MAGIC_LE)) {
      return prefix + "it is not a 64-bit Mach-O image at all (first bytes " +
        "${header.take(4).joinToString(" ") { "%02X".format(it) }}), $remedy"
    }
    val fileType = machOFileType(header)
    if (fileType != MH_DYLIB) {
      return prefix + "its Mach-O filetype is $fileType rather than MH_DYLIB ($MH_DYLIB), $remedy"
    }
    return null
  }

  /**
   * Why this cache closure must not be shipped, or `null` when every image in it is one `dyld` could load.
   *
   * The same check [nonDynamicFrameworkRefusal] applies to the framework, applied to the closure beside it: the
   * framework loads each of these by `@rpath/<subdir>/…`, so a single image that is not a 64-bit Mach-O dylib means
   * `Library not loaded` at launch, before `main`, with nothing in the build log pointing here. Reads 16 bytes per
   * image, negligible next to the copy itself.
   */
  public fun unloadableCacheImageRefusal(images: List<File>): String? {
    val broken = images.filterNot { isLoadableDylib(machOHeaderOf(it)) }
    if (broken.isEmpty()) return null
    val shown = broken.take(3).joinToString("; ") { "${it.name} (${it.length()} B)" }
    val more = broken.size - 3
    return "${broken.size} of ${images.size} images in the cache closure ${if (broken.size == 1) "is" else "are"} " +
      "not a loadable 64-bit Mach-O dylib — $shown" + (if (more > 0) ", +$more more" else "") + ". " +
      "The dynamic framework loads every one of them by @rpath, so shipping them would build green and " +
      "then kill the app at launch with `Library not loaded`. Deleting the build directory has the " +
      "closure rebuilt from scratch"
  }

  /** `MH_MAGIC_64` + `MH_DYLIB`: what every cache image and every dynamic framework binary must be. */
  private fun isLoadableDylib(header: ByteArray): Boolean =
    header.size >= MACH_O_HEADER_BYTES &&
      header.copyOf(4).contentEquals(MACH_O_64_MAGIC_LE) &&
      machOFileType(header) == MH_DYLIB

  /** The `filetype` field of a little-endian 64-bit Mach-O header. */
  private fun machOFileType(header: ByteArray): Int = (header[12].toInt() and 0xFF) or
    ((header[13].toInt() and 0xFF) shl 8) or
    ((header[14].toInt() and 0xFF) shl 16) or
    ((header[15].toInt() and 0xFF) shl 24)

  /** The first [MACH_O_HEADER_BYTES] bytes of [file], or fewer when it is shorter; never throws. */
  public fun machOHeaderOf(file: File): ByteArray =
    runCatching { file.inputStream().use { it.readNBytes(MACH_O_HEADER_BYTES) } }.getOrDefault(ByteArray(0))

  /** `magic`, `cputype`, `cpusubtype`, `filetype`: the four fields this check needs. */
  private const val MACH_O_HEADER_BYTES: Int = 16

  /** `MH_DYLIB`, the filetype of every `-produce framework` dynamic image. */
  private const val MH_DYLIB: Int = 6

  /** `MH_MAGIC_64`, little-endian. */
  private val MACH_O_64_MAGIC_LE =
    byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte())

  /** What a static framework's binary is: an `ar` archive of `.o` files. */
  private val AR_MAGIC = "!<arch>".toByteArray()

  private fun isCacheDylib(file: File): Boolean =
    file.isFile &&
      file.name.endsWith(".dylib") &&
      file.parentFile?.name == "bin" &&
      !file.path.contains(".dSYM")
}
