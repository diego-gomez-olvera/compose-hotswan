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

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Task
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.services.ServiceReference
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.work.DisableCachingByDefault
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Properties
import java.util.concurrent.TimeUnit
import javax.inject.Inject

// iOS simulator warm-restart hot-reload leg: pure helpers, unit-tested without a live KMP build.
//
// A Compose Multiplatform `shared` module is relinked as a uniquely named dynamic Kotlin/Native
// framework and copied into a booted simulator app's Documents container, where an in-app container
// `dlopen`s it and swaps the root UIViewController: no xcodebuild, reinstall or relaunch. Native code
// is not bytecode-instrumented (Kotlin/Native is closed-world, so `shouldInstrumentPlatform` stays
// `false`); this leg links and delivers.

/**
 * Extracts the framework names from a klib manifest's `linkerOpts` value, such as
 * `linkerOpts=-framework FirebaseMessaging` from a klib that `cinterop`s a host framework. Several
 * `-framework X` pairs interleaved with other flags are handled.
 */
internal fun parseFrameworksFromLinkerOpts(linkerOpts: String): List<String> {
  val tokens = linkerOpts.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
  val result = LinkedHashSet<String>()
  var i = 0
  while (i < tokens.size) {
    if (tokens[i] == "-framework" && i + 1 < tokens.size) {
      result += tokens[i + 1]
      i += 2
    } else {
      i++
    }
  }
  return result.toList()
}

/**
 * All host frameworks referenced by a klib `default/manifest` (a `key=value` properties file): the
 * union of the `-framework X` names of every key containing `linkeropts`, case-insensitively, so
 * target-suffixed variants count too.
 */
internal fun frameworksFromKlibManifest(manifestText: String): List<String> {
  val props = Properties()
  runCatching { props.load(manifestText.reader()) }
  val frameworks = LinkedHashSet<String>()
  for ((key, value) in props) {
    if (key.toString().lowercase().contains("linkeropts")) {
      frameworks += parseFrameworksFromLinkerOpts(value.toString())
    }
  }
  return frameworks.toList()
}

/**
 * The host frameworks a single klib references. Handles both klib shapes on a native compile
 * classpath: a zip-form `*.klib` (published and cinterop klibs) and a dir-form klib (konan platform
 * libraries, some project outputs). A non-klib or unreadable entry yields an empty list.
 */
internal fun frameworksReferencedByKlib(klib: File): List<String> {
  if (!klib.exists()) return emptyList()
  val manifestText: String? = when {
    klib.isDirectory -> File(klib, "default/manifest").takeIf { it.isFile }?.let {
      runCatching { it.readText() }.getOrNull()
    }
    // Any file may be a zip-form klib (some have no `.klib` extension); a non-zip file just fails the
    // entry lookup.
    klib.isFile -> readZipEntryText(klib, "default/manifest")
    else -> null
  }
  return manifestText?.let { frameworksFromKlibManifest(it) } ?: emptyList()
}

private fun readZipEntryText(zip: File, entryPath: String): String? = runCatching {
  java.util.zip.ZipFile(zip).use { zf ->
    zf.getEntry(entryPath)?.let { entry ->
      zf.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
    }
  }
}.getOrNull()

/**
 * Whether [framework] is an Apple SDK framework that the simulator link resolves on its own and that
 * must therefore not be stubbed: `true` iff [sdkFrameworksDir] (the simulator SDK's
 * `System/Library/Frameworks`) contains `<framework>.framework`.
 *
 * A `null` [sdkFrameworksDir] (xcrun or SDK unavailable) returns `false`, so the caller stubs it.
 * Over-stubbing is harmless under the dynamic framework's `-undefined dynamic_lookup` flat-namespace
 * link, while under-stubbing a third-party framework fails the link with "framework not found".
 */
internal fun isSystemFramework(framework: String, sdkFrameworksDir: File?): Boolean =
  sdkFrameworksDir != null && File(sdkFrameworksDir, "$framework.framework").isDirectory

/**
 * The clang `-arch` slice for an iOS simulator target, derived from the target name so no konan
 * target reflection is needed: `iosSimulatorArm64` → `arm64`, `iosX64` → `x86_64`.
 */
internal fun clangArchForTarget(targetName: String): String =
  if (targetName.lowercase().contains("x64")) "x86_64" else "arm64"

/**
 * The clang `-target` triple for a stub built for an iOS simulator target. It must carry the
 * `-simulator` platform or the reload framework's `ld` rejects the stub with "building for
 * 'iOS-simulator', but linking in dylib built for 'macOS'". The low deployment floor (13.0) keeps the
 * stub compatible with any app's minimum OS.
 */
internal fun simulatorTargetTriple(targetName: String): String =
  "${clangArchForTarget(targetName)}-apple-ios13.0-simulator"

/**
 * Symbols an iOS image always resolves from the platform (ObjC/ARC runtime, C++ unwind personality,
 * compiler-rt helpers, Swift runtime). They appear undefined in a cinterop klib's stub bitcode but
 * must never be stubbed: `libobjc` and `libSystem` own them.
 */
internal fun isPlatformProvidedSymbol(symbol: String): Boolean =
  symbol.startsWith("_objc_") ||
    symbol.startsWith("_swift_") ||
    symbol.startsWith("_dispatch_") ||
    symbol.startsWith("_dyld_") ||
    symbol.startsWith("__Unwind_") ||
    // compiler-rt / libc++abi helpers are all double-underscored after the Mach-O `_` prefix.
    symbol.startsWith("___")

/**
 * Parses `nm -u <file>` output into linker symbol names. `nm` prints a bare name per line for a
 * Mach-O object but `<addr-blank> U _name` for LLVM bitcode, so both shapes are accepted; blank
 * lines, `nm:` diagnostics and archive banners (`foo.a(bar.o):`) are dropped.
 */
internal fun parseUndefinedSymbols(nmOutput: String): List<String> {
  val out = LinkedHashSet<String>()
  for (raw in nmOutput.lineSequence()) {
    val line = raw.trim()
    if (line.isEmpty() || line.endsWith(":") || line.startsWith("nm:")) continue
    // `U _name` (bitcode / verbose) or a bare `_name`.
    val token = line.substringAfterLast(' ').trim()
    if (token.isEmpty() || !token.startsWith("_")) continue
    out += token
  }
  return out.toList()
}

/**
 * The C source of a stub framework that defines [symbols].
 *
 * An empty translation unit is not enough: it links only because the reload framework's final link
 * dead-strips the unused cinterop wrappers. A Kotlin/Native dynamic cache is a fully linked dylib that
 * keeps every declaration, so the reference survives and `dyld` aborts with
 * `symbol not found in flat namespace '_FirebaseMessagingVersionNumber'`. (`-Wl,-U` cannot help:
 * `-undefined dynamic_lookup` overrides it.)
 *
 * Each symbol becomes a pointer-sized zero datum named by its raw linker name through an `__asm__`
 * label, so names that are not C identifiers (`_OBJC_CLASS_$_FIRMessaging`) are emitted verbatim. A
 * data definition is the safe shape for an unknown symbol kind; the reload path never dereferences
 * these.
 *
 * The definitions are weak on purpose: Mach-O coalesces weak definitions across images and a strong
 * definition anywhere in the process wins. When the host app really links the framework, its real
 * symbol is used and the stub is inert; only genuinely absent symbols fall back to zero.
 */
internal fun stubSourceForSymbols(symbols: List<String>): String {
  if (symbols.isEmpty()) return ""
  val sb = StringBuilder()
  sb.append("/* generated by hotswan — weak fallbacks for cinterop-referenced framework symbols */\n")
  symbols.forEachIndexed { i, symbol ->
    sb.append("__attribute__((weak, visibility(\"default\"))) void *hotswan_stub_")
      .append(i)
      .append(" __asm__(\"")
      .append(symbol)
      .append("\") = 0;\n")
  }
  return sb.toString()
}

/**
 * Generates iOS simulator stub frameworks (`hotswanGenerateIosStubs<Target>`).
 *
 * Populates `build/hotswan-ios-stubs/<target>/`, a `-F` search path of the dynamic reload framework,
 * with an `X.framework/X` dylib for every non-system host framework the compilation's klibs reference
 * (`linkerOpts=-framework X`). Each stub weakly defines exactly the symbols that framework's cinterop
 * glue leaves undefined (surveyed with `nm -u` over the klib's `default/targets/<t>/native/<name>.bc`);
 * see [stubSourceForSymbols].
 *
 * The app's static production framework defers host frameworks (such as FirebaseMessaging) to the
 * app's final link, where SPM supplies them. The dynamic reload framework must still link on its own,
 * so each `-framework X` needs an `X.framework/X` on the search path; `-undefined dynamic_lookup` and
 * the flat namespace then resolve the real symbols from the host app at runtime.
 *
 * Wired as a `dependsOn` of the framework link task, so the stubs exist before the link consumes them.
 */
@DisableCachingByDefault(because = "Builds the stubs with the host Xcode toolchain (xcrun nm, clang), which is not a tracked input")
public abstract class HotReloadIosStubTask : DefaultTask() {

  /**
   * The native compilation's compile-time klib classpath (`compileDependencyFiles`), whose
   * `default/manifest` files are scanned for `-framework` linker opts. Path-insensitive: only the
   * manifest content matters.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  public abstract val klibFiles: ConfigurableFileCollection

  /** The iOS simulator target name (e.g. `iosSimulatorArm64`); selects the clang `-arch` slice. */
  @get:Input
  public abstract val targetName: Property<String>

  /** Root of the generated stub frameworks, `build/hotswan-ios-stubs/<target>/` (a `-F` search dir). */
  @get:OutputDirectory
  public abstract val stubOutputDir: DirectoryProperty

  init {
    group = HOTSWAN_IOS_TASK_GROUP
    description =
      "Generates empty stub .framework dylibs for the non-system host frameworks the shared " +
      "module's klibs reference, so the dynamic hot-reload framework links (iOS simulator)."
    // A named class, not a lambda: this Spec is serialized into the configuration cache entry.
    outputs.upToDateWhen(NoStubDegradedLastTime())
  }

  @TaskAction
  internal fun generate() {
    val outDir = stubOutputDir.get().asFile
    outDir.mkdirs()
    // Cleared first: this run's own outcome decides whether the next build may skip this task. See
    // [NoStubDegradedLastTime].
    degradedStubMarker().delete()

    // Union the host frameworks referenced across the classpath, remembering which klib asked for each:
    // that klib's cinterop stub bitcode tells us which symbols the stub must define.
    val referenced = LinkedHashSet<String>()
    val frameworkToKlibs = LinkedHashMap<String, MutableList<File>>()
    for (klib in klibFiles.files) {
      val frameworks = frameworksReferencedByKlib(klib)
      referenced += frameworks
      for (framework in frameworks) {
        frameworkToKlibs.getOrPut(framework) { mutableListOf() } += klib
      }
    }
    if (referenced.isEmpty()) {
      logger.info("hotswan-ios: no `-framework` klib references — no stubs needed for {}", targetName.get())
      return
    }

    val sdkFrameworksDir = resolveSimulatorSdkFrameworksDir()
    if (sdkFrameworksDir == null) {
      logger.warn(
        "hotswan-ios: could not resolve the iOS-simulator SDK frameworks dir (xcrun unavailable?) — " +
          "every referenced framework will be stubbed. This is link-safe (dynamic_lookup) but may " +
          "shadow a system framework; install Xcode command-line tools to refine.",
      )
    }
    val toStub = referenced.filterNot { isSystemFramework(it, sdkFrameworksDir) }
    logger.info(
      "hotswan-ios: {} referenced framework(s) {}, stubbing {} non-system: {}",
      referenced.size,
      referenced,
      toStub.size,
      toStub,
    )

    // The stub must be built for the iOS simulator platform, not the host default (macOS): the full
    // `-target <arch>-apple-ios<ver>-simulator` triple plus the simulator `-isysroot`.
    val targetTriple = simulatorTargetTriple(targetName.get())
    val sdkPath = resolveSimulatorSdkPath()
    val failures = mutableListOf<String>()
    for (framework in toStub) {
      // Survey the symbols this framework's cinterop klibs leave undefined (see [stubSourceForSymbols]).
      // A survey miss degrades to an empty stub.
      val symbols = surveyFrameworkSymbols(frameworkToKlibs[framework].orEmpty())
      logger.info(
        "hotswan-ios: stub {} defines {} surveyed symbol(s){}",
        framework,
        symbols.size,
        if (symbols.isEmpty()) " (empty stub — link-only, as before)" else ": $symbols",
      )
      val source = File(temporaryDir, "hotswan-stub-$framework.c")
        .apply { writeText(stubSourceForSymbols(symbols)) }
      generateStub(outDir, framework, targetTriple, sdkPath, source)?.let { failures += it }
    }
    if (failures.isNotEmpty()) reportDegradedStubs(failures)
  }

  /**
   * A stub that could not be built turns the hot-reload legs off, never the developer's build.
   *
   * This task is a `dependsOn` of the reload framework's link and of [HotSwanIosDynamicCacheTask],
   * which puts it on `embedAndSignAppleFrameworkForXcode`, i.e. on every iOS simulator Debug build of
   * every consumer, reloading or not. Throwing here would turn a missing command-line toolchain into a
   * red app build for a feature the developer did not ask for.
   *
   * Degrading is safe because a stub is an empty dylib on a `-F` search path, linked only into HotSwan's
   * own reload framework and its dynamic caches; nothing Xcode ships links one. Both reload legs then
   * fail by name on their own (`konanc` cannot find `-framework X` and [HotSwanIosDynamicCacheTask]
   * prints it; the reload framework's link fails and the reload reports it).
   *
   * The marker is needed because the remedy (`xcode-select --install`) changes none of this task's
   * declared inputs; without it the task would stay `UP-TO-DATE` with a stub-less directory. See
   * [NoStubDegradedLastTime].
   */
  private fun reportDegradedStubs(failures: List<String>) {
    runCatching {
      degradedStubMarker().apply { parentFile?.mkdirs() }.writeText(failures.joinToString("\n"))
    }
    logger.lifecycle(
      "HotSwan iOS: ${failures.size} host-framework stub(s) could not be generated, so the hot-reload " +
        "legs that need them are OFF for this build and will say so by name. Your app is unaffected: " +
        "these stubs are linked only into HotSwan's own reload framework, never into the framework " +
        "Xcode ships, and edits meanwhile take the full reload. Install the Xcode command-line " +
        "toolchain (`xcode-select --install`) and build again — HotSwan re-runs this step until it " +
        "succeeds.\n" + failures.joinToString("\n") { "  \u2022 $it" },
    )
  }

  /** Records that the last run degraded; read only by [NoStubDegradedLastTime]. */
  internal fun degradedStubMarker(): File = File(temporaryDir, "stub-degraded.txt")

  /**
   * Forces a re-run after a degraded run: the remedy for the only failure this task can have (a missing
   * or broken clang toolchain) changes no declared input or output, so Gradle alone would answer
   * `xcode-select --install` with `UP-TO-DATE` and an unchanged, stub-less output directory.
   */
  internal class NoStubDegradedLastTime : Spec<Task> {
    override fun isSatisfiedBy(task: Task): Boolean {
      val marker = (task as HotReloadIosStubTask).degradedStubMarker()
      if (!marker.isFile) return true
      task.logger.info("HotSwan iOS: re-running {} because its last run could not build every stub.", task.name)
      return false
    }
  }

  /**
   * The linker symbols the stub for a framework must define: every symbol left undefined by the
   * cinterop stub bitcode (`default/targets/<t>/native/<name>.bc`) of the klibs that reference it,
   * minus those the platform always provides.
   *
   * The `included/<name>.a` archives are not surveyed: they hold a cinterop's own implementation and
   * are linked directly, while the bitcode is the glue that reaches out to the host framework. Any
   * failure (unreadable klib, no `nm`, no bitcode) yields an empty list, i.e. an empty stub.
   */
  private fun surveyFrameworkSymbols(klibs: List<File>): List<String> {
    val symbols = LinkedHashSet<String>()
    for (klib in klibs) {
      for (bitcode in cinteropStubBitcodeOf(klib)) {
        val result = runProcess(listOf("xcrun", "nm", "-u", bitcode.absolutePath), timeoutSec = 60)
        if (result.exit != 0) {
          logger.info("hotswan-ios: nm could not survey {} (exit {}) — stub stays empty", bitcode, result.exit)
          continue
        }
        symbols += parseUndefinedSymbols(result.out).filterNot { isPlatformProvidedSymbol(it) }
      }
    }
    return symbols.toList()
  }

  /**
   * The `default/targets/<target>/native/<name>.bc` cinterop stub bitcode inside [klib], for both klib
   * shapes: a dir-form klib yields the files in place; a zip-form klib is extracted into
   * [temporaryDir] first (`nm` needs a real path). Never throws.
   */
  private fun cinteropStubBitcodeOf(klib: File): List<File> {
    if (!klib.exists()) return emptyList()
    if (klib.isDirectory) {
      val targets = File(klib, "default/targets")
      if (!targets.isDirectory) return emptyList()
      return targets.listFiles().orEmpty()
        .flatMap { File(it, "native").listFiles().orEmpty().toList() }
        .filter { it.isFile && it.name.endsWith(".bc") }
        .sortedBy { it.absolutePath }
    }
    return runCatching {
      java.util.zip.ZipFile(klib).use { zf ->
        zf.entries().toList()
          .filter { !it.isDirectory && it.name.endsWith(".bc") && it.name.contains("/native/") }
          .sortedBy { it.name }
          .map { entry ->
            val dest = File(temporaryDir, "survey/${klib.name}/${entry.name}")
            dest.parentFile.mkdirs()
            zf.getInputStream(entry).use { input -> dest.outputStream().use { input.copyTo(it) } }
            dest
          }
      }
    }.getOrDefault(emptyList())
  }

  /** Builds one stub; returns `null` on success, or the reason it could not be built. */
  private fun generateStub(
    outDir: File,
    framework: String,
    targetTriple: String,
    sdkPath: String?,
    source: File,
  ): String? {
    val fwDir = File(outDir, "$framework.framework").apply { mkdirs() }
    val dylib = File(fwDir, framework)
    // Absolute self `install_name`: the reload framework records this path, and dyld's flat namespace
    // then resolves the real symbols from the host app at runtime.
    val cmd = buildList {
      add("clang")
      add("-x")
      add("c")
      add("-target")
      add(targetTriple)
      if (sdkPath != null) {
        add("-isysroot")
        add(sdkPath)
      }
      add("-shared")
      add("-install_name")
      add(dylib.absolutePath)
      add("-o")
      add(dylib.absolutePath)
      add(source.absolutePath)
    }
    val result = runProcess(cmd, timeoutSec = 120)
    if (result.exit != 0 || !dylib.isFile) {
      // Leave nothing that reads as a stub: an empty `X.framework` directory with no binary inside is
      // a shape the `-F` search path would accept and `ld` would then fail on far from here.
      fwDir.deleteRecursively()
      return "`$framework` (clang exit ${result.exit}): " + (result.out + result.err).trim().takeLast(600)
    }
    return null
  }

  /** Raw iOS simulator SDK path (`xcrun --sdk iphonesimulator --show-sdk-path`), for `-isysroot`. */
  private fun resolveSimulatorSdkPath(): String? =
    runProcess(listOf("xcrun", "--sdk", "iphonesimulator", "--show-sdk-path"), timeoutSec = 30)
      .takeIf { it.exit == 0 }?.out?.trim()?.takeIf { it.isNotEmpty() }

  private fun resolveSimulatorSdkFrameworksDir(): File? {
    val sdkPath = resolveSimulatorSdkPath() ?: return null
    return File(sdkPath, "System/Library/Frameworks").takeIf { it.isDirectory }
  }
}

/**
 * Reclaims the host-side link outputs of earlier iOS reloads.
 *
 * Every full reload links a fresh framework (and dSYM) that is dead once copied into the simulator,
 * and Gradle never removes it: the link task is non-incremental, so `RemovePreviousOutputsStep` never
 * empties its output directory (see the `binary.outputDirectoryProperty` note in
 * `registerIosReloadForTarget`). Each reload links into its own `<family>/<baseName>/` directory, so
 * earlier reloads' directories are outside any task's declared output and deleting them cannot create
 * overlapping outputs or disturb the link task's up-to-date check or cache key.
 *
 * Every sibling of [currentOutputDir] is a previous reload's output: a `<baseName>/` directory, or a
 * bare `<baseName>.framework` / `.dSYM` directly in the family directory.
 *
 * Fail-closed: runs only when [currentOutputDir]'s name is exactly [baseName]. If the wiring ever
 * pointed at a shared directory (`hotswanReloadDebugFramework`), this deletes nothing rather than
 * mistaking the target's `bin/<target>/` for the family directory and deleting the app's own
 * `debugFramework/`. Deletion failures are ignored (a locked directory must never fail a reload).
 * Returns the names removed.
 */
internal fun reclaimStaleIosReloadOutputs(currentOutputDir: File, baseName: String): List<String> {
  if (baseName.isBlank() || currentOutputDir.name != baseName) return emptyList()
  val familyDir = currentOutputDir.parentFile ?: return emptyList()
  val siblings = familyDir.listFiles() ?: return emptyList()
  val removed = ArrayList<String>()
  for (entry in siblings) {
    if (entry.name == baseName) continue
    if (runCatching { entry.deleteRecursively() }.getOrDefault(false)) removed += entry.name
  }
  return removed
}

/**
 * Delivers an iOS simulator reload (`hotswanReload<Target>`).
 *
 * After the dynamic `hotswanReload<Debug>Framework<Target>` link task produces `<baseName>.framework`,
 * this copies it into the booted simulator app's Documents container (`xcrun simctl
 * get_app_container <udid> <bundleId> data` + `/Documents`) through atomic staging (copy to
 * `.stg_<base>.framework`, then move), so the in-app container never sees a half-written bundle. It
 * is the native warm-restart counterpart of the JVM/Android [HotReloadTask].
 *
 * Registered only when the IDE passes `-PhotswanIosBaseName=...`, so a normal Android, Desktop, JS,
 * wasm or native device build never sees it.
 */
@DisableCachingByDefault(because = "Copies a framework into the booted simulator's app container; the result lives outside the build")
public abstract class HotReloadIosTask : DefaultTask() {

  /**
   * The linked framework's parent directory: this reload's own link output directory,
   * `build/bin/<target>/hotswanReloadDebugFramework/<baseName>/`, wired from the framework binary's
   * `outputDirectoryProperty`. The bundle is `<frameworkParentDir>/<baseName>.framework`. The
   * `<baseName>` segment keeps the link task's declared output exclusive to one reload, which is what
   * lets [reclaimStaleIosReloadOutputs] delete its siblings (see the `binary.outputDirectoryProperty`
   * note in `registerIosReloadForTarget`). `@Internal`: produced by the link task and resolved at
   * execution; this task is never up to date (its output is the live simulator container).
   */
  @get:Internal
  public abstract val frameworkParentDir: DirectoryProperty

  /** The per-reload, all-lowercase framework base name (`-PhotswanIosBaseName`, e.g. `hotswanreload7`). */
  @get:Input
  public abstract val baseName: Property<String>

  /** The booted simulator UDID (`-PhotswanIosUdid`). Required at execution; a clear failure otherwise. */
  @get:Input
  @get:Optional
  public abstract val udid: Property<String>

  /**
   * The installed app bundle id whose container receives the framework. Resolved (by the plugin,
   * at config time) from `-PhotswanIosBundleId` → `hotswan.iosBundleId` property → the
   * `hotSwanCompiler { iosBundleId }` extension. Required at execution; a clear failure otherwise.
   */
  @get:Input
  @get:Optional
  public abstract val bundleId: Property<String>

  /**
   * The Gradle root project directory, used only as a last-resort bundle id source: with no bundle id
   * configured, the task looks for a single `.xcodeproj` and reads its app `PRODUCT_BUNDLE_IDENTIFIER`.
   */
  @get:Internal
  public abstract val projectRootPath: Property<String>

  /**
   * The module's op-stream manifest (`<module>/build/generated/hotswan-v2/op-stream-manifest.json`,
   * `OpStreamManifestWriter.RELATIVE_PATH` in `:interpreter-compiler-pre`). When it exists and the
   * booted app's op-stream reload server is reachable, [deliverToSimulator] pushes the reload over the
   * socket and skips the warm-restart framework copy; any miss falls back to the copy.
   *
   * `@Internal`, not `@InputFile`: this task always re-runs, and an `@InputFile` pointing at a manifest
   * that is not produced yet would fail Gradle's "input file does not exist" validation. Unset skips the
   * fast path.
   */
  @get:Internal
  public abstract val manifestFile: RegularFileProperty

  /**
   * The op-stream manifests of this module's transitive dependency projects, wired at configuration
   * time by [InterpreterCompilerGradlePlugin] `registerIosCrossModuleOpStreamManifests` (a
   * configuration-cache-safe `Provider<RegularFile>` capture, like the `exit-registrars.json`
   * aggregation).
   *
   * With only [manifestFile], a `@Composable` declared in a dependency module (e.g. `:app:ui-components`
   * for an entry `:app:shared`) is in neither the gate's current declaration set nor the pushed request:
   * the silent-stale gate has nothing to object to, and the socket push reports success while the edited
   * composable stays stale. With the dependency manifests, the gate sees (and names) a cross-module edit
   * it cannot apply, and one it can apply is carried in the push.
   *
   * `@Internal` for the same reason as [manifestFile]. Empty for a single-module consumer.
   */
  @get:Internal
  public abstract val dependencyManifestFiles: ConfigurableFileCollection

  /**
   * Why the build's other modules cannot reach this reload, when HotSwan could not hand itself to them (isolated
   * projects without the settings plugin), or empty. Printed with a reload that installed nothing, under the `note`
   * head: the build-log warning is not on screen when the IDE runs this task with `-q`.
   */
  @get:Internal
  public abstract val handOffNote: Property<String>

  /**
   * The resolved dependency graph roots of the iOS simulator `main` compilations: the exact, transitive,
   * evaluation-order-independent source of the cross-module set.
   *
   * [dependencyManifestFiles] comes from a configuration-time walk over `Configuration.dependencies` in
   * the entry project's `afterEvaluate`. A sibling evaluated later still has an empty `configurations`
   * container then, so the walk cannot expand through it (`:app:shared → :app:ui-components →
   * :app:design-system` drops the third module), and `configureondemand=true` reduces it to direct
   * dependencies. An omitted module is fail-open for the silent-stale gate: its declarations are in
   * neither `current` nor the baseline, so an edit to it passes vacuously. Resolution forces every
   * participating project to be configured, so the resolved graph is complete.
   *
   * A lazy `Provider` resolved at execution, not at configuration: configuration-cache safe and free for
   * builds that run no reload, and by then the compile this task depends on has already resolved the
   * same configuration. One entry per simulator target's `main` compilation; their union is exact since
   * they share source sets. Empty falls back to [dependencyManifestFiles] alone.
   */
  @get:Internal
  public abstract val resolvedCompileGraphs: ListProperty<ResolvedComponentResult>

  /**
   * Gradle project path → absolute path of that project's `op-stream-manifest.json`, for every project
   * in the build except this task's own; turns [resolvedCompileGraphs]' project paths into files.
   *
   * Captured at configuration time because `Project` is unreachable at execution. Values are lazily
   * derived strings, so a subproject that changes its `buildDir` later still resolves correctly and the
   * map serialises into the configuration cache as plain data. The own project is excluded (and
   * re-filtered at execution) because [pushOpStreamReloadOverSocket] already receives it as
   * [manifestFile]; seeing it twice would make every declaration a cross-manifest duplicate.
   */
  @get:Internal
  public abstract val manifestByProjectPath: MapProperty<String, String>

  /**
   * This module's silent-stale gate baseline shard,
   * `<module>/build/generated/hotswan-v2/`[BASELINE_SHARD_FILE_NAME]: a `key → fp` map of
   * [manifestFile]'s `reloadableDecls` as of the last delivery that refreshed the device.
   *
   * [pushOpStreamReloadOverSocket] diffs the current fingerprints against the union of this shard and
   * the dependency shards, and refuses the socket fast path when a changed declaration is not a covered
   * composable. Promoted (atomically, with every dependency's shard) only after a real framework copy,
   * never after a socket push or by the fast task. A copy not witnessed by the container marker also
   * records the simulator in the [BASELINE_UNCONSUMED_SUFFIX] sidecar so the delivery is retried.
   * Absent or corrupt reads as an empty baseline.
   */
  @get:Internal
  public abstract val baselineFingerprintFile: RegularFileProperty

  /**
   * Set `true` only by the link-free `hotswanReload<Target>Fast` task ([InterpreterCompilerGradlePlugin]
   * `registerIosFastReloadLeg`), which depends on the op-stream manifest producer and not on the
   * framework link. When `true`, [deliver] never resolves [frameworkParentDir] (unset on that task), and
   * a socket miss logs "fast-path unavailable" and returns, since there is no framework to copy. Absent
   * means `false`.
   */
  @get:Input
  @get:Optional
  public abstract val fastPathOnly: Property<Boolean>

  /**
   * The full reload's task path (`:app:shared:hotswanReloadIosSimulatorArm64`), named as the remedy when
   * the fast task cannot reload. Set by `registerIosFastReloadLeg` for the same target so the two legs
   * cannot drift apart. Absent, the refusal names no command.
   */
  @get:Input
  @get:Optional
  public abstract val fullReloadTaskPath: Property<String>

  /**
   * Whether [fullReloadTaskPath]'s task is registered in this build; `registerIosSimulatorReloadLeg`
   * registers it only when `-PhotswanIosBaseName` is present.
   *
   * The fall-back from the fast leg to the full reload is performed by the IDE, as a second Gradle
   * invocation with a freshly minted `-PhotswanIosBaseName`. A CLI user running only
   * `hotswanReload<Target>Fast` has no such second step, so the refusal must not promise a fall-back
   * that nothing will perform.
   *
   * `finalizedBy(<full task>)` is not an option: the full task needs a per-reload unique base name,
   * because Kotlin/Native bakes the framework's ObjC class-name prefix from the output file name and iOS
   * `dlclose` is a no-op, so a reused name resolves the stale class (see `registerIosReloadForTarget`'s
   * `binary.baseName` note). Minting one per fast invocation would cost a configuration-cache miss and a
   * Kotlin/Native link on every fast reload, the two costs the link-free leg exists to avoid.
   */
  @get:Input
  @get:Optional
  public abstract val fullReloadInThisBuild: Property<Boolean>

  /**
   * Absolute paths of the files the IDE says this reload is about, from
   * `-PhotswanIosChangedSources=<path>,<path>,…` (`,` or the platform path separator; see
   * [parseChangedSourcePaths]). Empty when the property is not passed.
   *
   * When the IDE says files changed but the manifest's declarations show no reloadable change, the
   * manifest must not win: an edit that moves no declaration fingerprint (an import swap, a change
   * inside a construct the fingerprints do not span) would otherwise report
   * `reloaded … instantly (0 update(s))` and stay stale. Only paths a manifest's build stamp lists are
   * considered, so editing an `androidMain` file does not force an iOS warm restart.
   */
  @get:Internal
  public abstract val changedSourcePaths: ListProperty<String>

  /**
   * Gradle path of the [HotSwanIosReloadDeltaTask] in this reload's graph, the key its cost was recorded
   * under ([recordIosReloadDeltaStage]), so [IosStage.DELTA] shows on this leg's stage line instead of
   * inside the IDE's `upstream` composite.
   *
   * Set at the one site that creates the dependency edge
   * ([InterpreterCompilerGradlePlugin.iosDeltaReloadGraphEdge]), so producer and reader keys match by
   * construction. Absent unless `-PhotswanIosDynamicCache=true`; then [takeIosReloadDeltaStage] reads
   * nothing.
   */
  @get:Internal
  public abstract val deltaStageKey: Property<String>

  /**
   * The reload delta this build's graph produced,
   * `<module>/build/hotswan-ios-dyncache/<target>/reload-out/hotswan-reload-delta.dylib`: the same
   * `RegularFile` provider [HotSwanIosReloadDeltaTask.outputDelta] is set from.
   *
   * Its presence is not evidence of freshness. The path is stable and the delta task declares no
   * outputs, so a file may be left from an earlier reload (under `-x`, with only the full leg requested,
   * or with the flag off). [iosDeltaRouteFor] establishes freshness from [deltaStageKey]'s
   * consumed-on-read record and from the file's ordering against [deltaFreshnessInputs]; this property
   * only says where. Absent unless `-PhotswanIosDynamicCache=true`.
   */
  @get:Internal
  public abstract val deltaFile: RegularFileProperty

  /**
   * What the delta was compiled from: the app module's klib output, the same
   * `compilation.output.classesDirs` the delta task takes as `appKlibFiles`.
   *
   * The second freshness witness, which survives a lost stage record: a delta is written after the klib
   * it is built from, so a klib newer than the delta proves the delta predates the code it claims to
   * carry (the same rule as the device's `ClosureMoved`). `@Internal`: read at execution to compare
   * mtimes; as `@InputFiles` it would enter this task's up-to-date check, and this task must always
   * re-run.
   */
  @get:Internal
  public abstract val deltaFreshnessInputs: ConfigurableFileCollection

  // Inputs of the lazy delta build, set at the one flag-gated wiring site.
  //
  // The delta is built from this task's fall-back arm ([IosLazyDeltaBuild]), so a save the socket
  // carries, or one a refusal declines, never pays for `konanc`. [buildIosReloadDelta] is a plain
  // function over resolved values and [iosDynamicCacheDriver] is the one construction both callers use.
  //
  // All `@Internal`, for the same reason as above: this task always re-runs, so tracking them would
  // only buy a full klib fingerprint on every save. The wiring adds an explicit `dependsOn` on the same
  // collections, which keeps their producing tasks in the graph without the snapshot cost.

  /**
   * The declarations the app module's compile was told to install, recovered from its
   * `freeCompilerArgs` by [IosDeltaEntry.declsFromCompilerArgs]. This is the only reader of that set in
   * the reload: the same list goes to [iosDeltaRouteFor] and to the delta build, so they cannot disagree.
   */
  @get:Internal
  public abstract val deltaInstallDecls: ListProperty<String>

  /**
   * The record a resident compile left for this reload, set only on `hotswanReload<Target>Resident`. Its
   * presence is the resident mode: the unit's klib replaces the module compile's, the delta's contents
   * come from the record, and the save rides the delta rather than the instant push, whose op-streams no
   * module compile made.
   */
  @get:Internal
  public abstract val residentRecordFile: RegularFileProperty

  /**
   * Whether a resident save may take the instant push where the gate allows it, read per save
   * (`-PhotswanIosResidentInstant`, on unless `false`). Off, every resident save rides the delta.
   */
  @get:Internal
  public abstract val residentInstant: Property<Boolean>

  /**
   * Whether a resident save's gate may admit an added or removed private declaration
   * (`-PhotswanIosAddedPrivate`).
   */
  @get:Internal
  public abstract val addedPrivate: Property<Boolean>

  /** The record [deliver] read, when [residentRecordFile] holds a compiled unit. */
  private var resident: IosResidentRecord.Compiled? = null

  /**
   * [residentRecordFile] holds a revert: there is no unit and no module compile ran, so only the
   * zero-update branch may conclude the save (an uninstall, or nothing to do); anything else goes back
   * to the Gradle compile.
   */
  private var residentRevert: Boolean = false

  /** The native compilation's `compileDependencyFiles`: the klib closure the delta links against. */
  @get:Internal
  public abstract val deltaKlibFiles: ConfigurableFileCollection

  /** `build/hotswan-ios-dyncache/<target>`, root of the `deps/` `app/` `reload/` layout. */
  @get:Internal
  public abstract val deltaCacheRoot: DirectoryProperty

  /** Generated empty host-framework stubs, so a cinterop klib's `-framework X` resolves. */
  @get:Internal
  public abstract val deltaStubFrameworkDir: DirectoryProperty

  /**
   * Where this target's klib topologies are published and selected:
   * `<rootProject>/build/hotswan-ios-topology/<target>`.
   *
   * This is what lets a leaf module ride a delta at all. Its own closure is structurally incomplete
   * (HotSwan's iOS runtime scopes its dependencies `compileOnly` so applying the plugin cannot move a
   * consumer's Compose version), so it builds its delta in the topology of the module that owns the
   * framework. See [IosBorrowedTopology].
   */
  @get:Internal
  public abstract val deltaTopologyRegistry: DirectoryProperty

  /** `konanc -Xbackend-threads`; unset leaves the compiler's own default. */
  @get:Internal
  public abstract val deltaBackendThreads: Property<Int>

  /** The Gradle native target name, e.g. `iosSimulatorArm64`; selects the konan target. */
  @get:Internal
  public abstract val deltaTargetName: Property<String>

  /**
   * The `literal-keys/` scope this target's compile writes and declares as its output, so a compile
   * cache hit restores it; absent reads the shared directory.
   */
  @get:Internal
  public abstract val literalKeysScope: Property<String>

  /**
   * The per-invocation reload-receipt accumulator, the machine-readable twin of the `hotswan-ios: `
   * lines this task prints. Wired like `HotReloadTask.receiptRecorder`; see [HotReloadReceiptRecorder]
   * for why a `BuildService` is what identifies "this Gradle invocation".
   *
   * `@ServiceReference` lets Gradle inject the shared instance and track the service dependency
   * (configuration-cache safe); the matching `registerIfAbsent` is in [init]. Several tasks register
   * the same service, so the Android, Desktop and iOS legs of one build accumulate into one receipt.
   */
  @get:ServiceReference(ReloadReceiptWriterContract.RECORDER_SERVICE_NAME)
  public abstract val receiptRecorder: Property<HotReloadReceiptRecorder>

  /**
   * Injected so [init] can register [receiptRecorder] as a task-completion listener: the only way this
   * build learns that a task other than a reload leg failed (the Kotlin/Native link this task depends
   * on, an extractor, a compile). Under the IDE's `--continue` multi-leg reload, that is the difference
   * between an honest fallback and a receipt reporting a green for a failed build. See
   * [receiptLegsToPublish].
   */
  @get:Inject
  public abstract val buildEventsListenerRegistry: BuildEventsListenerRegistry

  init {
    // Always deliver: the output is the running simulator app's Documents, not a tracked file.
    outputs.upToDateWhen { false }
    // A convention (not `set`) so the plugin or a test can still override it. A lazy `Provider`
    // captured at configuration time is configuration-cache safe.
    changedSourcePaths.convention(
      project.providers.gradleProperty(IOS_CHANGED_SOURCES_PROPERTY).map { parseChangedSourcePaths(it) },
    )
    group = HOTSWAN_IOS_TASK_GROUP
    description =
      "Hot-reloads a booted iOS-simulator app with the latest code (full reload: rebuilds the " +
      "framework and refreshes the running UI)."
    // The reload receipt, registered idempotently. `rootDir` is the root project's directory because the
    // IDE resolves `build/hotswan/reload-receipt.json` against it; every task computes the same value, so
    // which one wins `registerIfAbsent` does not matter. `init` runs at configuration time, so touching
    // `project` here is configuration-cache safe.
    // `onTaskCompletion` must take the registration's provider, never the `@ServiceReference` property:
    // handing it the property fails the build under the configuration cache ("Unsupported provider is
    // registered as a task completion listener"). Same rule as `HotReloadTask`.
    @Suppress("LeakingThis")
    val recorder = project.gradle.sharedServices.registerIfAbsent(
      ReloadReceiptWriterContract.RECORDER_SERVICE_NAME,
      HotReloadReceiptRecorder::class.java,
    ) { spec -> spec.parameters.rootDir.set(project.rootDir) }
    receiptRecorder.convention(recorder)
    buildEventsListenerRegistry.onTaskCompletion(recorder)
  }

  @TaskAction
  internal fun deliver() {
    // The capability handshake. It must stay the first statement of this task action.
    // The IDE derives the iOS outcome by scanning this task's stdout. It refuses to read a bare `exit 0`
    // as a green `reloaded (0 class(es))` only for runs that announced this line, because the Gradle
    // plugin is pinned per project while the IDE plugin updates independently: an older plugin prints no
    // handshake and keeps the lenient interpretation. Both task shapes (the full `hotswanReload<Target>`
    // and the link-free `hotswanReload<Target>Fast`) reach here, and it precedes every throw and return
    // below, so even a failing task proves it is marker-capable. `quiet` is required: the IDE runs Gradle
    // with `-q`. `HotReloadIosSignalContractTest` fails if an exit is inserted above it.
    logger.quiet(HotReloadIosMarkers.CAPABILITY)
    // The machine-readable twin of the prose below: the receipt carries the same outcome as typed fields.
    // [deliverLegs] fills the draft at each terminal decision and `finally` hands it over, so a leg that
    // throws still lands in the receipt as `FAILED` with the exception's message, which lets a
    // `--continue` multi-leg reload report "one leg applied, another failed because …". Nothing here may
    // precede the handshake, and the `try` only wraps; it never decides.
    val receipt = ReloadReceiptLegDraft(ReceiptLegKind.IOS, path)
    // `startedAtUnixMs` is sampled as close to the action's first statement as the handshake allows: the
    // IDE subtracts it from its own `pb.start()` stamp to recover what Gradle did before this task ran.
    // Both are `currentTimeMillis` on the same host.
    val stages = IosStageClock()
    val startedAtUnixMs = System.currentTimeMillis()
    val startedNanos = System.nanoTime()
    // The delta task's record of what it spent and produced, consumed on read. Taken first because the
    // routing decision needs it before anything ships ("did this reload build a delta?"), a record read
    // later could be skipped by a throw and re-believed by the next reload, and taking it once keeps the
    // stage line's `delta=` and the routing's freshness witness in agreement. `runCatching`: an instrument
    // may never change an outcome, and a lost record degrades to "no delta this reload", a fall-back.
    val upstreamDelta = runCatching { takeIosReloadDeltaStage(deltaStageKey.orNull) }.getOrNull()
    // The delta build is lazy and runs at most once per task action: it is invoked from inside
    // [iosDeltaRouteFor], past every refusal that needs no image, so a save the socket carries never pays
    // for it. Memoised because [deliverLegs] loops over simulators and one image serves all of them.
    val deltaBuild = IosLazyDeltaBuild(::buildIosReloadDeltaNow)
    try {
      // A resident reload stands on its compile's record; with no compiled unit there is nothing to
      // reload, and the save belongs to the Gradle compile.
      residentRecordFile.orNull?.asFile?.let { file ->
        val refusal = when (val record = IosResidentRecord.read(file)) {
          is IosResidentRecord.Compiled ->
            iosResidentRecordRefusal(record.manifestToken, manifestFile.orNull?.asFile).also { if (it == null) resident = record }
          is IosResidentRecord.Reverted ->
            iosResidentRecordRefusal(record.manifestToken, manifestFile.orNull?.asFile).also { if (it == null) residentRevert = true }
          is IosResidentRecord.Refused -> record.reason
          null -> "no resident compile ran"
        }
        if (refusal != null) {
          iosResidentUnavailable(receipt, refusal)
          return
        }
      }
      deliverLegs(receipt, stages, deltaBuild)
    } catch (failure: Throwable) {
      receipt.failedWith(failure)
      throw failure
    } finally {
      // In `finally`, so the stage line exists for every outcome (instant success, fast miss, a thrown
      // leg); the slow reloads are the ones that do not end green. `quiet`: the IDE runs Gradle with `-q`.
      // The receipt goes first and the line is under `runCatching`: unwinding from the `catch` above, a
      // throw here would replace the real failure and skip the receipt. Instrumentation may never change
      // an outcome.
      receiptRecorder.get().record(receipt.build())
      runCatching {
        // Fold in the cost of the reload delta: the lazy build's own record when this action built one,
        // otherwise the record taken at the top of this action (left by an explicitly invoked
        // `hotswanIosReloadDelta<Target>`). No record means no `delta=` on the line, the normal shape of a
        // save the socket carried or a refusal declined.
        val deltaBuilt = deltaBuild.record ?: upstreamDelta
        deltaBuilt?.let { stages.add(IosStage.DELTA, it.millis) }
        val taskNanos = System.nanoTime() - startedNanos
        val split = iosUpstreamSplit(
          receiptRecorder.get().taskWallsSnapshot(),
          thisTaskPath = path,
          thisTaskStartedAtUnixMs = startedAtUnixMs,
          taskOutcomes = receiptRecorder.get().taskOutcomesSnapshot(),
        )
        val legStages = stages.legStages(startedAtUnixMs, taskNanos, deltaBuilt?.producedBytes).copy(
          // Provenance is read from which arm of the elvis won rather than re-derived, so it cannot drift.
          deltaInsideTask = deltaBuilt?.let { it === deltaBuild.record },
          deltaKnMs = deltaBuilt?.konanMillis,
        ).withUpstreamFrom(split)
        // Every upstream field goes through [withUpstreamFrom]; a field set where nobody reads it is the
        // same as absent.
        logger.quiet(iosLegStagesLine(legStages))
      }
    }
  }

  /**
   * The delivery itself, split out of [deliver] only so the receipt draft can be completed in a
   * `finally`.
   *
   * The IDE passes every selected `iossim:` device in one comma-separated `-PhotswanIosUdid`, so this
   * emits a terminal outcome line per simulator, while a receipt leg is per task. The reduction is
   * worst-wins ([worseIosOutcome]): a stale simulator must not hide behind a live one (like the IDE's
   * `IosSimVerdicts.mixed`), and a fast miss must survive an instant success on a sibling, or the IDE's
   * full-reload fallback, which keys on that miss, never fires for the simulator that needs it.
   *
   * Counts are reduced with max, not sum ([mergeIosSimulatorOutcome]): every simulator receives the same
   * edit, so summing would report one 3-update edit on two simulators as 6 `acceptedClasses`.
   */
  private fun deliverLegs(
    receipt: ReloadReceiptLegDraft,
    stages: IosStageClock,
    deltaBuild: IosLazyDeltaBuild,
  ) {
    val base = baseName.get()
    // The link-free fast task never copies a framework and does not set `frameworkParentDir`, so the
    // linked framework is resolved only for the full task; on a socket miss the fast task signals
    // "fast-path unavailable" instead.
    val fast = fastPathOnly.getOrElse(false)
    // The IDE passes all selected `iossim:<UDID>` devices as one comma-separated `-PhotswanIosUdid`;
    // splitting it reloads every booted simulator in one push.
    val udids = parseIosUdids(udid.orNull)
    if (udids.isEmpty()) {
      throw GradleException(
        "hotswan-ios: no simulator UDID — pass `-PhotswanIosUdid=<booted-udid>` " +
          "(or `-PhotswanIosUdid=<udid1>,<udid2>,…` for several booted simulators; the IDE plugin " +
          "passes this from the selected `iossim:` device(s)).",
      )
    }
    val bundleValue = bundleId.orNull?.takeIf { it.isNotBlank() }
      ?: autodetectBundleIdOrNull()
      ?: throw GradleException(
        "hotswan-ios: no app bundle id — pass `-PhotswanIosBundleId=<id>`, set " +
          "`hotswan.iosBundleId` / `hotSwanCompiler { iosBundleId.set(\"<id>\") }`, or keep a single " +
          "`.xcodeproj` under the project for auto-detection.",
      )

    val frameworkDir = if (fast) {
      null // the fast task links nothing; there is no `<base>.framework` to copy.
    } else {
      val outputDir = frameworkParentDir.get().asFile
      File(outputDir, "$base.framework").also { dir ->
        if (!dir.isDirectory) {
          throw GradleException(
            "hotswan-ios: linked framework not found at $dir — did " +
              "`linkHotswanReloadDebugFramework<Target>` run? (this task `dependsOn` it).",
          )
        }
        // Reclaim the previous reloads' link output ([reclaimStaleIosReloadOutputs]) before the copy, so
        // a delivery that then fails cannot leave the build directory unbounded. `info`: routine
        // housekeeping, not part of a reload's verdict.
        val reclaimed = reclaimStaleIosReloadOutputs(outputDir, base)
        if (reclaimed.isNotEmpty()) {
          logger.info("hotswan-ios: reclaimed ${reclaimed.size} stale reload framework dir(s): $reclaimed")
        }
      }
    }

    // Deliver into every selected simulator that is booted. A genuine failure on any one still aborts
    // (its exception names that simulator) rather than leaving it stale.
    //
    // A simulator that is not booted is an ordinary state, not an error: a developer may select two
    // simulators and run one. `xcrun simctl get_app_container` on a shut-down one exits 149 with
    // `Unable to lookup in current state: Shutdown`, so it is skipped with a note naming it
    // ([iosSimulatorSkipNote]) and the reload succeeds on the rest. If all of them are unavailable, the
    // leg fails: a green build over a simulator that never received the edit is a silent-stale. The
    // message names each simulator and its state.
    val unavailable = LinkedHashMap<String, String>()
    var reached = 0
    for (sim in udids) {
      val skipped =
        deliverToSimulator(sim, bundleValue, base, frameworkDir, fast, receipt, stages, deltaBuild)
      if (skipped == null) {
        reached++
      } else {
        unavailable[sim] = skipped.reason
        // `quiet`, under the diagnostic-note head, which the IDE streams to the tool window and
        // `resolveIosGradleFailureReason` excludes from failure-reason picking: the run still succeeded.
        logger.quiet(IOS_DIAGNOSTIC_NOTE_HEAD + iosSimulatorSkipNote(sim, skipped))
      }
    }
    if (reached == 0) {
      throw GradleException(iosNoReachableSimulatorMessage(unavailable, bundleValue))
    }
  }

  /**
   * Delivers the linked `<base>.framework` into one booted simulator's app Documents container
   * (`xcrun simctl get_app_container <udid> <bundleId> data` + `/Documents`, atomic copy then rename).
   * The per-simulator `hotswan-ios: delivered …` line is printed here; the IDE parses it for success.
   *
   * @return `null` when the simulator was reached (delivered to, pushed to, or refused by the fast leg),
   *   or the reason it could not be reached at all, which [deliver] turns into a skip note and, when no
   *   simulator is reachable, into the leg's failure. A genuine error on a booted simulator throws.
   */
  private fun deliverToSimulator(
    udidValue: String,
    bundleValue: String,
    base: String,
    frameworkDir: File?,
    fastPathOnly: Boolean,
    receipt: ReloadReceiptLegDraft,
    stages: IosStageClock,
    deltaBuild: IosLazyDeltaBuild,
  ): IosSimUnreachable? {
    // Resolve the app's data container → Documents (created if the app has not written it yet).
    //
    // The path moves only when the app is reinstalled, so the `simctl` spawn is skipped whenever the
    // daemon memo can still prove itself ([takeIosAppContainerMemo] owns that fail-closed argument). The
    // lookup is inside the bracket on purpose: a hit is `container=0ms`, a stage that ran and cost
    // nothing, unlike an absent key, which means "never ran" ([IosStageClock]).
    val container = stages.time(IosStage.CONTAINER) {
      takeIosAppContainerMemo(udidValue, bundleValue)
        ?.let { IosContainerResolution(it.path, it.spawnedAtUnixMs, spawn = null) }
        ?: run {
          val spawnedAtUnixMs = System.currentTimeMillis()
          val result = runProcess(
            listOf("xcrun", "simctl", "get_app_container", udidValue, bundleValue, "data"),
            timeoutSec = 30,
          )
          IosContainerResolution(result.out.trim(), spawnedAtUnixMs, spawn = result)
        }
    }
    val containerPath = container.path
    // A memo hit was admitted only after `<path>/Documents` was found on disk, so only a spawn can fail
    // here, and the message quotes the spawn's own words. A memo hit also skips the state question; it is
    // re-asked later, where it matters ([iosMemoNeedsStateQuestion]).
    container.spawn?.takeIf { it.exit != 0 || containerPath.isEmpty() }?.let { failed ->
      // Error, or a simulator that is not running? `simctl` answers both questions with the same exit
      // code and its prose is neither stable nor localised, so ask instead of pattern-matching. The query
      // runs only on this failure path, so ordinary reloads never pay for it.
      iosSimulatorUnreachable(udidValue, simulatorStatus(udidValue))?.let { return it }
      throw GradleException(
        "hotswan-ios: could not resolve the app container for bundle `$bundleValue` on simulator " +
          "`$udidValue` — is the simulator booted and the app installed? " +
          (failed.err.ifBlank { failed.out }).trim(),
      )
    }
    val documents = File(containerPath, "Documents").apply { mkdirs() }
    // Tell the delta task which app it builds for. It runs upstream of this task with no simulator,
    // no container and no image, so only a path crosses, never a verdict: the delta task re-derives its
    // verdict live from this container's port file ([iosDeltaSupersededRefusalFor]), so nothing here can
    // go stale in a way that suppresses a usable delta.
    //
    // Armed here, where the container is resolved, and not in the delta-routing arm below, because the
    // socket path returns long before that; arming only on the fall-back would break the chain and pay
    // for an unusable image again on the next save. A blank [deltaStageKey] (flag off, or the full leg)
    // records nothing.
    keepIosDeltaTargetDocuments(deltaStageKey.orNull, documents.absolutePath)
    // Seed the gate baseline from the installed build on a session's first save. It needs the container
    // (for the per-simulator `.container` record) and must be on disk before `fastReloadGate` reads the
    // shards. In steady state it is a few `isFile` reads; the `simctl` spawn it can cost is paid only
    // while a shard is still empty. See [seedBaselineFromInstalledBuild].
    seedBaselineFromInstalledBuild(documents, udidValue, bundleValue)
    // The resident unit was compiled against the kept klib, whose cache on this machine must be the image
    // the installed app loaded. konanc checks neither, and a delta bound to another build of the module
    // loads beside the real one.
    resident?.let {
      iosResidentImageRefusal(udidValue, bundleValue, documents)?.let { reason ->
        // Reached: the simulator answered. Recorded as the leg's miss so a sibling's success cannot hide it.
        iosResidentUnavailable(receipt, "$reason (simulator $udidValue)")
        return null
      }
    }
    // The memo's only re-issue point, called where the app itself proved it answered through this
    // container: the socket `Ok` (its port came from `<containerPath>/Documents/hotswan_v2_port` and its
    // image identity was checked against the reply) and the container's delivery `.ack`. Any other
    // outcome, including a throw, leaves the memo consumed and the next reload re-spawns `simctl`.
    val containerProvenLive = {
      keepIosAppContainerMemo(udidValue, bundleValue, containerPath, container.spawnedAtUnixMs)
    }

    // Socket fast path: when the booted app's op-stream reload server is reachable (it wrote its loopback
    // port to `<Documents>/hotswan_v2_port`) and an op-stream manifest exists, push the reload frame and
    // skip the framework copy. [fastPathDecision] picks the branch; the helper never throws.
    //
    // The cross-module manifest set is resolved first, and a failure there refuses the fast path
    // ([dependencyManifestRefusalReason]) instead of degrading to fewer modules: a dropped module's
    // declarations are in neither the gate's `current` set nor its baseline, so an edit to it would pass
    // vacuously. The warm-restart copy relinks the whole dependency graph and is correct regardless.
    //
    // The whole attempt is one stage; the push and the settle are measured inside it and subtracted, so
    // `gate` is what remains (see [legStages]).
    val push = stages.time(IosStage.FASTPATH) {
      val dependencies = dependencyManifestResolution()
      dependencies.refusalOrNull() ?: run {
        var instantTried = false
        val pushOnce = { residentInstantIds: Set<Int>? ->
          pushOpStreamReloadOverSocket(
            documents = documents,
            manifestFile = manifestFile.orNull?.asFile,
            dependencyManifestFiles = dependencies.files,
            buildId = base,
            pluginVersion = HotswanBuildConfig.VERSION,
            baselineFile = baselineFingerprintFile.orNull?.asFile,
            // The baseline shards' container records are keyed per simulator, so the gate must know which
            // one this delivery targets; otherwise a second simulator reads the other one's record.
            udid = udidValue,
            // The IDE's view of what changed. Empty unless `-PhotswanIosChangedSources` was passed; a
            // non-empty set over sources this compile reads makes a zero-update instant success (which
            // pushes nothing and proves nothing) illegal.
            changedSourcePaths = runCatching { changedSourcePaths.getOrElse(emptyList()) }
              .getOrDefault(emptyList()),
            // Channel for the false-covered ID-parity audit. Must be `quiet`: the IDE runs Gradle with
            // `-q`. The message carries the `hotswan-ios: note` head, which the IDE streams to the tool
            // window but excludes from failure-reason picking (`resolveIosGradleFailureReason`); the
            // device's own install count stays the authority on what landed.
            note = { logger.quiet(it) },
            // The two stages measured inside this bracket and subtracted from `gate`.
            stages = stages,
            residentDeltaOnly = resident != null,
            residentInstantIds = residentInstantIds,
            residentInstantTried = { instantTried = true },
            zeroUpdateOnly = residentRevert,
            literalKeysScope = literalKeysScope.orNull,
            installedSidecars = resident?.let { File(it.installedSidecars) } ?: iosInstalledSidecarsUnder(deltaCacheRoot.orNull?.asFile),
            addedPrivate = addedPrivate.getOrElse(true),
          )
        }
        // A resident save tries the instant push where the gate allows it, against what the installed
        // build registered; if that does not land, it is asked again without it, which yields the delta.
        val instant = resident?.let {
          iosResidentInstant(residentInstant.getOrElse(true), File(it.installedSidecars), dependencies.files)
        }
        (instant as? IosResidentInstant.Off)?.let { logger.quiet("hotswan-ios: note — {}", iosResidentInstantOffNote(it)) }
        val first = pushOnce((instant as? IosResidentInstant.On)?.registeredIds)
        if (instantTried && iosResidentInstantMissed(first)) {
          logger.quiet("hotswan-ios: note — {}", iosResidentInstantMissNote(first))
          when (val again = pushOnce(null)) {
            // The instant push was already tried; handing a delta miss back to it would try it twice.
            is OpStreamPushResult.NotApplicable -> again.copy(instantAllowed = false)
            else -> again
          }
        } else {
          first
        }
      }
    }
    // A memo hit skipped the `simctl` spawn and with it the failure branch above that asks whether this
    // simulator is still running, so ask here instead, but only when the app answered with silence (no
    // port file, nothing listening, a connect that threw): the only outcome a shut-down simulator can
    // produce, and one a live app never does. [iosMemoNeedsStateQuestion] owns that argument.
    //
    // Before the branch below on purpose, so the full leg never copies a framework into a dead
    // simulator's container and waits out `IOS_DELIVERY_ACK_TIMEOUT_MS`. [deliver] turns the refusal
    // into the per-simulator skip note, or into the leg's failure when this was the only simulator.
    if (iosMemoNeedsStateQuestion(fromMemo = container.spawn == null, push = push)) {
      iosSimulatorUnreachable(udidValue, simulatorStatus(udidValue))?.let { return it }
    }
    // Before the dispatch, because the only arm that ships on a refusal is COPY, reached exactly when
    // this is the full leg. See [iosStaleBuildOutputRefusal] for why this refusal differs from every
    // other `NotApplicable` the full leg may ignore.
    iosStaleBuildOutputRefusal(push, fastPathOnly)?.let { throw GradleException(it) }
    when (fastPathDecision(push, fastPathOnly)) {
      // The socket accepted and installed the op-streams: the reload is live; skip the framework copy.
      FastDecision.APPLIED -> {
        push as OpStreamPushResult.Applied
        logger.quiet(
          "hotswan-ios: reloaded {} instantly ({} update(s), no rebuild needed) " +
            "(udid={}, bundle={}) route={}",
          base,
          push.installedCount,
          udidValue,
          bundleValue,
          // The IDE reads `noop` as "nothing to reload" and any other zero as red; see [noOpProven].
          if (push.installedCount == 0 && push.noOpProven) IOS_ROUTE_NOOP else "instant",
        )
        // One line per file for the IDE's literal fast path. The head carries no `hotswan-ios:`, so the
        // tool window does not show it and a failure reason is never picked from it.
        iosInterpretedSourceLines(push).forEach { logger.quiet(it) }
        // The device refused some streams, but none the edit depended on ([verifyPushLanded]); those
        // composables keep their correct compiled baseline, so the reload is a true success. They are
        // still reported, because a permanently refused composable is a latent coverage hole and silence
        // would hide it. `quiet` (the IDE runs Gradle with `-q`). The `hotswan-ios: the app declined`
        // head is folded into the reload outcome by the IDE (`parseReloadResult`) and excluded from
        // failure-reason picking (`resolveIosGradleFailureReason`); keep them in lockstep.
        if (push.incidentallyRejected.isNotEmpty()) {
          // The device's reason is appended (trailing `{}`, empty on a runtime without a reason
          // trailer), so the head and the existing sentence stay exactly what the IDE folds and
          // `HotReloadIosSignalContractTest` pins.
          logger.quiet(
            "hotswan-ios: the app declined {} of {} pushed update(s), none of them part of your edit: {} — " +
              "those composables keep their built-in version; editing one falls back to the " +
              "full reload.{}",
            push.pushedCount - push.installedCount,
            push.pushedCount,
            namedInGateOrder(push.incidentallyRejected),
            push.incidentallyRejectedReasons,
          )
        }
        // A version skew the device reported about itself, `quiet` for the same reason: a mismatched pair
        // of halves is what a user needs to see, rather than deduce from a stranger failure later.
        if (push.wireSkewNote.isNotEmpty()) logger.quiet("hotswan-ios: {}", push.wireSkewNote)
        // What the composition did with the update, reported right under the success line. An installed
        // op-stream proves the runtime took the code, not that the screen changed, so the device is asked
        // ([confirmIosOpStreamRender]) and its answer is reported here.
        //
        // Every outcome gets a note, including the good one:
        // a confirmed reload and an unconfirmed one must not print identically, or the check cannot be
        // falsified. `quiet`, under the `hotswan-ios: note` head, so the IDE streams it and never picks it
        // as a failure reason. An uninstall arms no render confirm, so its verdict is Unanswered (the
        // receipt reads it as "cannot tell"); only the sentence differs, since "were installed" would be
        // false.
        val renderVerdict = iosRenderVerdict(push.renderConfirm)
        // One value for the prose line and the receipt, so the two channels cannot disagree. An uninstall
        // and a zero-update ask no render confirm, so they have nothing to caveat.
        val renderOnlyCaveat = iosRenderNote(renderVerdict)
          .takeIf { !push.settledByUninstall && push.installedCount > 0 && iosRenderNeedsCaveat(renderVerdict) }
        // A composition stop this push caused is a caveat on this save, as on the delta arm.
        val renderCaveat = listOfNotNull(push.compositionStoppedNote, renderOnlyCaveat).joinToString("; ").ifEmpty { null }
        if (push.settledByUninstall) {
          logger.quiet(
            "hotswan-ios: note — {}",
            "the app dropped the block(s) on its compose thread, and their compiled bodies render on its " +
              "next frame; an uninstall arms no render confirm, so none was asked",
          )
        } else if (push.installedCount == 0) {
          // Nothing was pushed, so no render confirm was due; "were installed" would be false.
          logger.quiet("hotswan-ios: note — {}", iosZeroUpdateNote(push.noOpProven, push.literalPatchesDropped))
          handOffNote.orNull?.takeIf { it.isNotEmpty() }?.let { logger.quiet("hotswan-ios: note — {}", it) }
        } else if (renderCaveat != null) {
          logger.quiet("hotswan-ios: render check — {}", renderCaveat)
          if (renderOnlyCaveat == null) logger.quiet("hotswan-ios: note — {}", iosRenderNote(renderVerdict))
        } else {
          logger.quiet("hotswan-ios: note — {}", iosRenderNote(renderVerdict))
        }
        // When landing the edit reset state, say what that cost. Same `note` head: the reload succeeded.
        push.stateResetNote?.let { logger.quiet("hotswan-ios: note — {}", it) }
        push.unsaveableStateNote?.let { logger.quiet("hotswan-ios: note — {}", it) }
        iosUnadjudicatedNote(push.renderConfirm)?.let { logger.quiet("hotswan-ios: note — {}", it) }
        // The receipt's twin of the lines above. `acceptedClasses` is the device's own install count, and
        // the declined count derives from the same two numbers the prose renders, so receipt and log agree.
        //
        // `reachedScreen` is the device's answer ([iosRenderReachedScreen]) and stays `null` where this leg
        // cannot tell: nothing answered, nothing was on screen, or only part of the push was observed.
        // `true` only when every installed update re-ran; `false` only on positive contrary evidence.
        // `renderedClasses` carries that count separately, so `acceptedClasses` keeps its meaning.
        receipt.mergeIosSimulatorOutcome(
          // A proven no-op is the receipt's "nothing to reload" (green, never stale), like the prose's
          // `route=noop`.
          outcome = if (push.installedCount == 0 && push.noOpProven) ReceiptLegOutcome.NO_CLASSES else ReceiptLegOutcome.INSTANT,
          pushedClasses = push.pushedCount,
          acceptedClasses = push.installedCount,
          declinedClasses = (push.pushedCount - push.installedCount).coerceAtLeast(0),
          reachedScreen = iosRenderReachedScreen(renderVerdict),
          renderedClasses = iosRenderedKeyCount(renderVerdict),
          renderCaveat = renderCaveat,
          message = if (push.incidentallyRejected.isEmpty()) {
            ""
          } else {
            "the app declined ${push.pushedCount - push.installedCount} of ${push.pushedCount} pushed " +
              "update(s), none of them part of your edit: ${namedInGateOrder(push.incidentallyRejected)}"
          },
        )
        // Proof that this container path is the live app's: the port under its `Documents` reached a
        // server that installed our streams and passed the image-identity check. Re-issue the memo so the
        // next reload skips the `simctl` spawn ([takeIosAppContainerMemo] explains why no other exit does).
        containerProvenLive()
        return null // the simulator was reached; the op-streams are installed and live.
      }

      // Link-free fast task and the socket path did not apply: there is no linked framework to copy, so
      // signal "fast-path unavailable" (the IDE falls back to the full task) and stop here.
      FastDecision.FALLBACK -> {
        val reason = when (push) {
          is OpStreamPushResult.Failed -> push.reason
          is OpStreamPushResult.NotApplicable -> push.reason
          is OpStreamPushResult.Applied -> "applied" // unreachable: Applied ⇒ APPLIED
        }
        // A revert compiled nothing, so this save has no delta or instant push: the module compile takes it.
        if (residentRevert) {
          iosResidentUnavailable(receipt, "the revert could not be settled by uninstall: $reason (simulator $udidValue)")
          return null
        }
        // The delta tier, and the one place it may act: the socket path did not apply, there is no
        // framework to copy, and what follows otherwise is the IDE's full, state-destroying warm restart.
        // An edit the socket carried never reaches this arm.
        //
        // The pure [iosDeltaRouteFor] decides before a byte is written: publish the image, or say why not
        // and fall through to what would have happened anyway. `deltaFile` is set only from the dependency
        // edge the dynamic-cache flag gates, so with the flag off this block is a single `orNull` check.
        if (deltaFile.orNull != null) {
          val applied = routeAndShipIosReloadDelta(
            push = push,
            documents = documents,
            base = base,
            udidValue = udidValue,
            bundleValue = bundleValue,
            // The launch stamp is read here, where the target container is known, and passed: the
            // topology decision has no simulator to re-derive it from.
            deltaBuild = { decls -> deltaBuild.of(decls, iosAppLaunchStamp(documents)) },
            receipt = receipt,
            stages = stages,
            imageId = iosPortFileImageOrNull(documents),
          )
          if (applied) {
            // The container read what we wrote into this directory and answered about it, the same proof
            // as the framework leg's `.ack`, so the container memo may be re-issued.
            containerProvenLive()
            return null // reached, and the edit is live without a relink.
          }
        }
        // Without the resident rule this edit would have been pushed instantly, so a delta that did not
        // apply (the app warm-restarted since launch, the device refused it, ...) hands the save back to
        // the instant reload. Sending it to the full reload would also end the delta tier for the app's
        // life.
        if (resident != null && (push as? OpStreamPushResult.NotApplicable)?.instantAllowed == true) {
          iosResidentUnavailable(
            receipt,
            "its reload delta did not apply (the note above says why) and the instant reload can take this edit " +
              "(simulator $udidValue)",
          )
          return null
        }
        // Must be `quiet`: the IDE runs Gradle with `-q`, and if it never sees this miss line,
        // `iosFastMissed` stays false, its full-reload fallback never fires and an uncovered edit reports
        // "reloaded (0 class(es))" without being applied. The `instant reload unavailable` head is the
        // marker the IDE matches (`parseReloadResult` / `resolveIosGradleFailureReason`); keep them in
        // lockstep. [fastFallbackReport] picks the sentence after the head: the fall-back is performed by
        // the IDE in a second invocation, so a bare CLI run must not be told a rebuild is under way.
        logger.quiet(
          fastFallbackReport(
            reason = reason,
            fullReloadInThisBuild = fullReloadInThisBuild.getOrElse(false),
            fullReloadTaskPath = fullReloadTaskPath.orNull,
          ),
        )
        // The receipt's twin of the head the IDE keys its full-reload fallback on. `message` holds the
        // reason, not the rendered sentence: the remedy half is a CLI instruction chosen by
        // [fastFallbackReport], while the reason is the fact.
        receipt.mergeIosSimulatorOutcome(outcome = ReceiptLegOutcome.FAST_MISS, message = reason)
        return null // reached: the simulator answered; this leg has no payload for it.
      }

      // Full task and the socket path did not apply: fall through to the warm-restart framework copy.
      // Both outcome lines must be `quiet` (the IDE runs Gradle with `-q`) so the user learns why the
      // edit needed a rebuild. Their heads (`hotswan-ios: instant reload rejected` / `… not applicable`)
      // are excluded from failure-reason picking (`resolveIosGradleFailureReason`): the full reload still
      // runs.
      FastDecision.COPY -> when (push) {
        // A device that latched a revert reports it on the push after the one it discarded: the reverted
        // push's `Ok` was already on the wire when `HotSwanBlocks.finishReloadGate` ruled, so the runtime
        // returns `RestartRequired(<reason>)` at the top of the next reload (as Android does), which
        // `sendOpStreamReload` wraps as `Failed("restart required: …")` and `fastPathDecision` routes to
        // COPY, the full reload that applies the earlier edit. `instant reload rejected` would misread as
        // "this push was rejected", so the device's reason (already a full sentence) goes out under its
        // own head. Both heads stay `quiet` and excluded from failure-reason picking.
        is OpStreamPushResult.Failed ->
          if (isLatchedDeviceRevert(push.reason)) {
            // Not an outcome: the full reload continues below and sets the real one. This flag is the only
            // record that an earlier push was applied and then discarded on device, which explains an
            // edit the user watched disappear.
            receipt.revertedPrevious = true
            logger.quiet(
              "hotswan-ios: a previous instant reload was REVERTED on device ({}) — " +
                "doing the full reload instead.",
              push.reason,
            )
          } else {
            logger.quiet(
              "hotswan-ios: instant reload rejected ({}) — doing the full reload instead.",
              push.reason,
            )
          }

        is OpStreamPushResult.NotApplicable ->
          logger.quiet(
            "hotswan-ios: instant reload not applicable ({}) — doing the full reload instead.",
            push.reason,
          )

        is OpStreamPushResult.Applied -> Unit // unreachable: Applied ⇒ APPLIED
      }
    }

    // Atomic publish: copy into a staging bundle, then move it over the destination, so the container's
    // Documents poll never `dlopen`s a partially copied framework. Only the full task reaches here (the
    // fast task returned on APPLIED/FALLBACK), so [frameworkDir] is non-null.
    val sourceFramework = frameworkDir ?: throw GradleException(
      "hotswan-ios: internal error — the framework copy path was reached without a linked framework dir " +
        "(fastPathOnly=$fastPathOnly). Please report this.",
    )
    val staging = File(documents, ".stg_$base.framework")
    val destination = File(documents, "$base.framework")
    // Arm the delivery latch before the payload can be seen. The container acks each delivery into
    // `<Documents>/`[HOTSWAN_CONTAINER_ACK_NAME]; clearing the previous verdict first makes "a verdict
    // file exists" mean "a verdict for this delivery exists". The old contents become
    // [awaitDeliveryAck]'s `staleText`, so a filesystem where the delete silently fails still cannot
    // pass the previous verdict off as this one's.
    val ackFile = File(documents, HOTSWAN_CONTAINER_ACK_NAME)
    val staleAck = runCatching { ackFile.takeIf { it.isFile }?.readText() }.getOrNull()
    runCatching { ackFile.delete() }
    stages.time(IosStage.COPY) {
      // Bound `Documents/` before adding a framework to it. `destination` is a never-repeating name, so
      // the delete below only ever removes a bundle that does not exist yet; without this cleanup every
      // earlier delivery stays for the app session on a consumer without a reload container. See
      // [reclaimPriorIosDeliveries] for why removing them is safe even for a live image.
      val reclaimed = reclaimPriorIosDeliveries(documents, keep = setOf(staging.name, destination.name))
      if (reclaimed > 0) {
        logger.info("hotswan-ios: reclaimed {} superseded delivery/deliveries from {}", reclaimed, documents.path)
      }
      staging.deleteRecursively()
      destination.deleteRecursively()
      sourceFramework.copyRecursively(staging, overwrite = true)
      // Relocate before publishing, as the delta tier does (HotSwanIosReloadDeltaTask). Only a
      // shared-world link gives this framework an absolute cache reference, so with that switch off the
      // call finds nothing and the bytes are unchanged. With it on, skipping this makes `dyld` map a
      // second copy of the Kotlin world and the app dies in `CallInitGlobalPossiblyLock`.
      //
      // A throw fails the reload on purpose: the staged bundle is not published, and the switch is
      // opt-in, so the user asked for it by name and gets a loud failure rather than a quiet skip.
      iosRelocateDeliveredFrameworkNow(staging, base)?.let { rewrites ->
        // `quiet`: the IDE runs Gradle with `-q`, and this line is the only evidence that the delivered
        // framework loads one Kotlin world rather than two.
        logger.quiet(
          "hotswan-ios: relocated $rewrites cache reference(s) in the delivered framework, so it " +
            "shares the app's Kotlin world instead of mapping a second copy of it",
        )
      }
      if (!staging.renameTo(destination)) {
        // Cross-device or racy rename fallback; still ends at the destination bundle.
        staging.copyRecursively(destination, overwrite = true)
        staging.deleteRecursively()
      }
    }

    // Delivery report and promote-with-retry. A delivered framework is loaded only by the reload
    // container's Documents poll, and the container is a manual Swift line while `HotSwanReloadableRoot`
    // is auto-injected, so a plugin-only consumer may have nothing that consumes the payload. The presence
    // marker says a container exists, not that it loaded this payload, so the container acks each delivery
    // ([IosDeliveryVerdict]) and the verdict decides both the report and the retry record. Without an ack,
    // the marker inference is kept only for a runtime that predates the ack ([iosRuntimeReportsDeliveryAck]).
    //
    // The promote below runs unconditionally, because it is the gate's only seeding point (with no
    // baseline the socket fast path refuses everything), but the delivery outcome is also recorded per
    // simulator in each shard's [BASELINE_UNCONSUMED_SUFFIX] sidecar: while it stands,
    // [pushOpStreamReloadOverSocket] refuses the nothing-changed instant success
    // ([IOS_UNCONSUMED_RETRY_REASON]), so a never-loaded edit is re-delivered instead of reported as live.
    //
    // Every line here must be `quiet` (the IDE runs Gradle with `-q`). Refusals use the distinct
    // `hotswan-ios: delivery NOT consumed` head ([unconsumedDeliveryReport] / [unprovenDeliveryReport]);
    // the success head is printed only here, for a proven consumption, because
    // `output.contains("hotswan-ios: delivered")` is the IDE's definition of a successful iOS reload.
    val containerPresent = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).exists()
    // Asks both components, because the files have different writers: the port file's `image=` line is
    // the root's and the `.ack` is the container's. A container that acked the previous delivery is an
    // acking container whatever the root published; see [iosDeliveryAckExpected]. `staleAck` was read
    // above.
    val runtimeAcks = iosDeliveryAckExpected(documents, staleAck)
    // Wait only when a verdict is expected: a container is present (otherwise nothing will load the
    // payload) and the runtime acks. Otherwise this costs nothing, so a pre-ack app's reload stays fast.
    val ack = if (containerPresent && runtimeAcks) {
      stages.time(IosStage.ACK) {
        awaitDeliveryAck(staleText = staleAck) {
          ackFile.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
        }
      }
    } else {
      null
    }
    val proof = iosDeliveryProof(
      base = base,
      bundleId = bundleValue,
      udid = udidValue,
      ack = ack,
      containerMarkerPresent = containerPresent,
      runtimeReportsAck = runtimeAcks,
    )
    when (proof) {
      is IosDeliveryProof.Consumed -> logger.quiet(
        "hotswan-ios: delivered {}.framework → {} (udid={}, bundle={})",
        base,
        destination.absolutePath,
        udidValue,
        bundleValue,
      )

      is IosDeliveryProof.NotProven -> logger.quiet(proof.message)
    }
    // The receipt's twin of the `when` above, recorded after it so the two branch shapes
    // `HotReloadIosSignalContractTest` pins stay intact (the success head reachable only from
    // `Consumed`, every refusal printed by the single `NotProven -> logger.quiet(proof.message)` line).
    // An unproven delivery records `reachedScreen` as `false`, never `null`: "nothing proved it
    // rendered" is the fact a reader needs to refuse a green.
    receipt.mergeIosSimulatorOutcome(
      outcome = if (proof is IosDeliveryProof.Consumed) {
        ReceiptLegOutcome.DELIVERED
      } else {
        ReceiptLegOutcome.UNCONSUMED
      },
      // A tri-state: `true` claims device evidence, which only the container's ack provides. The
      // marker-only row of [iosDeliveryProof] has no ack, just a file that outlives the process that
      // wrote it, so it records `null`, the receipt's word for "this leg cannot answer" (as on the delta
      // arm).
      reachedScreen = when {
        proof is IosDeliveryProof.Consumed && proof.provenByAck -> true
        proof is IosDeliveryProof.Consumed -> null
        else -> false
      },
      message = (proof as? IosDeliveryProof.NotProven)?.message.orEmpty(),
    )
    // The stronger proof, about this directory rather than a port read out of it: the container loaded
    // the framework copied into `<containerPath>/Documents` and acked it. An unproven delivery leaves the
    // memo consumed, so a stale path re-spawns `simctl` on the next reload.
    if (proof is IosDeliveryProof.Consumed) {
      containerProvenLive()
      // This is also the instant the device turns the delta tier off. The container writes `consumed`
      // right after the embed that latches `warmRestarted = true`, so a proven-consumed delivery is the
      // warm restart, and from then on `HotSwanDeltaPoll` answers `delta-superseded`. `base` is the name
      // the swapped-in image reports as its Mach-O (`<base>.framework/<base>`, which lands in the port
      // file's `image=` line once its server rebinds), so remembering it lets the next save refuse before
      // it spends a `deltaack`. It must be learned here and not only from the ack: every full reload
      // delivers a new name, so an ack-only memo would be stale on every save.
      keepIosWarmRestartedImage(documents.absolutePath, base)
    }

    // Promote the current manifest fingerprints to the gate baseline only after a real framework copy,
    // which applies every changed declaration, covered or not. Never on a socket push (returned above),
    // never by the fast task, and never by a delta ship, whose evidence covers only a named subset; see
    // [routeAndShipIosReloadDelta]. Best-effort and atomic; a failure never breaks the reload. The
    // container UUID (`…/Application/<UUID>/Documents`) is recorded against this simulator's udid, so a
    // later reinstall invalidates it and a sibling simulator's delivery does not. The `consumed` flag
    // carries the delivery verdict into the per-shard retry record: only a proven consumption clears it.
    // One line: `IosDeltaRoutingTest` pins this as the only promoter by its text.
    promoteBaselineFingerprint(documents.parentFile?.name, udidValue, proof is IosDeliveryProof.Consumed, launchStamp = iosContainerLaunchStamp(documents), origin = fullBaselineOriginOrNull(documents, udidValue, bundleValue))
    return null // reached: the framework is in this simulator's Documents, whatever the container did.
  }

  /**
   * The declarations this build told the compile to carry, or empty when nothing did.
   *
   * Reads the baseline like `IosDeltaAbsentDeclsValueSource`: `.fullbaseline` first, because it is the
   * manifest as of the last delivery that advanced what the device runs, while the live manifest may
   * already have been rewritten by this build's own compile.
   */
  internal fun carriedAbsentDeclsOrEmpty(): Set<String> {
    val live = manifestFile.orNull?.asFile ?: return emptySet()
    // Same rule as the Xcode derivation, or the two disagree when this reload's seed did not rewrite the base.
    val baseline = File(live.parentFile, live.name + FULL_BASELINE_MANIFEST_SUFFIX)
      .takeIf { it.isFile }
      ?.let { iosXcodeBuildNewerThanBase(live, it) ?: it }
      ?: live.takeIf { it.isFile }
      ?: return emptySet()
    val text = runCatching { baseline.readText() }.getOrNull() ?: return emptySet()
    return deriveIosDeltaAbsentDecls(text) { readSourceTextOrNull(it) }.toSet()
  }

  /**
   * Decides whether to ship this reload's delta, and ships it only if the decision says so. Returns
   * `true` iff a compiled body from the delta is now installed and the leg may report an instant
   * success. The pure [iosDeltaRouteFor] decides first, before anything is written or waited for; every
   * other answer, including a publish or ack failure, is a named note and `false`, after which the
   * caller proceeds as if no delta existed. Only a `delta-installed` ack returns `true`.
   *
   * The baseline is not promoted here ([promoteBaselineFingerprint] has one caller, the framework copy):
   * its contract is a whole delivery, `delta-installed` is registry residency rather than a rendered
   * screen, and a promoted key is never `modified` again. Leaving delta-shipped keys `modified` means the
   * first save that touches anything the delta does not carry is refused by [iosDeltaRouteFor] and takes
   * the full leg, which re-seeds every key.
   *
   * That full leg is a warm restart, after which `HotSwanDeltaPoll` answers `delta-superseded` for the
   * rest of the process, so the delta tier is off until the app restarts. The host learns this
   * ([keepIosWarmRestartedImage]) and refuses by name before publishing, and
   * [keepIosDeltaTargetDocuments] lets the delta task skip building an image that would be refused. A
   * delta cannot target the warm-restarted world: Kotlin symbols are local to a `-produce framework`
   * image, while a shipped delta reaches `HotSwanBlocks#installNative` as an undefined import, and the
   * reload framework has its own `HotSwanBlocks` registry (see `HotSwanReloadContainer.warmRestarted`).
   *
   * `internal` so `IosDeltaShipDecisionTest` can drive the whole decision on a real task against a real
   * `Documents` directory.
   */
  @Suppress("LongParameterList")
  internal fun routeAndShipIosReloadDelta(
    push: OpStreamPushResult,
    documents: File,
    base: String,
    udidValue: String,
    bundleValue: String,
    deltaBuild: (List<String>) -> IosDeltaBuildOutcome?,
    receipt: ReloadReceiptLegDraft,
    stages: IosStageClock,
    imageId: String?,
    /**
     * The `0x1D` health-ledger reader, injectable so the containment/revert fold can be tested without a
     * live simulator. Defaults to the real poll ([pollIosDeltaReloadHealth]).
     */
    reloadHealth: (Int) -> IosReloadHealth? = ::pollIosDeltaReloadHealth,
    /** The `0x1F` render confirm, injectable like [reloadHealth]. */
    deltaRenderConfirm: (Int) -> IosRenderConfirm? = { confirmIosOpStreamRender(it) },
    /**
     * The `0x13` install-counter reader, used only to decide whether this ship may write a session record
     * (see the `keepIosInstalledBlocks` call below). Injected so tests do not dial the port their fixture
     * writes; defaults to the real poll.
     */
    installedBlocks: (Int) -> IosInstalledBlocks? = ::pollIosInstalledBlocks,
    /** The `0x23` uninstall, injectable like [installedBlocks]; see [IosDeltaRoute.Ship.uninstallFirst]. */
    uninstall: (Int, String?, IntArray, List<String>) -> IosUninstallOutcome =
      { p, image, keys, literals -> sendIosUninstall(p, image, keys, literals) },
  ): Boolean {
    val delta = deltaFile.orNull?.asFile
    // A resident save's delta was compiled with the record's absent set; read it back rather than derive
    // it a second time, so the two cannot differ.
    val carriedAbsent = resident?.absentDecls?.toSet() ?: carriedAbsentDeclsOrEmpty()
    val route = iosDeltaRouteFor(
      candidate = (push as? OpStreamPushResult.NotApplicable)?.deltaCandidate,
      carried = resident?.decls ?: deltaInstallDecls.getOrElse(emptyList()),
      // Re-derived from the same pure function and files the compile's `deltaAbsentDecls` came from. They
      // can disagree only if a source moved between the compile and this task, and that is safe: a set
      // too small keeps the refusal, and one too large ships an image whose `dlopen` fails by name
      // (`symbol not found in flat namespace`) and falls through to the full leg.
      carriedAbsent = carriedAbsent,
      delta = delta,
      containerPresent = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).exists(),
      warmRestartedImage = iosWarmRestartedImageOrNull(documents.absolutePath, imageId),
      build = deltaBuild,
    )
    if (route is IosDeltaRoute.Fallback) {
      // Named, never silent. `quiet` (the IDE runs Gradle with `-q`), under the `hotswan-ios: note` head:
      // information about a tier that declined, not a verdict.
      logger.quiet("hotswan-ios: note — no reload delta was used ({}).", route.reason)
      return false
    }
    val ship = route as IosDeltaRoute.Ship
    // Same `note` head as a declined tier: information, never a verdict. See [IosDeltaRoute.Ship.note].
    ship.note?.let { logger.quiet("hotswan-ios: note — {}", it) }
    // What this save reverted is uninstalled before the image goes out, so the reply's complete registry
    // proves the app runs none of it; the delta's own keys are accounted, since it installs them again.
    // If that cannot be settled, nothing ships.
    if (ship.uninstallFirst.isNotEmpty()) {
      val port = iosDeltaPortOrNull(documents)
      val byFunKey = (ship.carried + ship.uninstallFirst).associateBy(::declKeyToFunKey)
      val settled = port?.let {
        iosSettleRevertByUninstall(
          port = it,
          expectedImageId = imageId,
          unaccounted = ship.uninstallFirst,
          nameOfFunKey = byFunKey::get,
          accounted = { key -> key in ship.carried },
          uninstall = uninstall,
          literalKeys = (push as? OpStreamPushResult.NotApplicable)?.deltaCandidate?.staleLiteralKeys.orEmpty(),
        ) { line -> logger.quiet(line) }
      }
      if (settled == null) {
        logger.quiet(
          "hotswan-ios: note — no reload delta was used (the app still runs an earlier reload of {}, which this " +
            "save reverted, and it could not be put back first).",
          namedOrSummarised(ship.uninstallFirst),
        )
        return false
      }
      forgetIosUninstalledBlocks(documents.absolutePath, settled.retired)
      if (settled.uninstalled.isNotEmpty()) logger.quiet(IOS_DIAGNOSTIC_NOTE_HEAD + iosUninstallNote(settled))
    }
    // The device's install counter before anything ships, paired with the read after the ack: this
    // tier's only per-key evidence. `delta-installed` means at least one body reached the registry,
    // while `HotSwanBlocks.installNative` can refuse individual keys. The counter rises once per
    // accepted install, so `after - before == carried.size` means none was refused. `null` (older
    // runtime, unreachable app) means no session record.
    val installsBefore = iosDeltaPortOrNull(documents)?.let { installedBlocks(it) }?.installedStreams
    // The lower bound the health ledger is read against, so a containment or revert from an earlier
    // reload is never attributed to this one.
    val shippedAtUnixMs = System.currentTimeMillis()
    // A publish that threw is its own reason, not an ack timeout: nothing was put in front of the app.
    val published = runCatching { shipIosReloadDelta(documents, ship.delta, base, stages) }
    // Learn the supersession from the device. `delta-superseded` is latched there
    // (`HotSwanReloadContainer.warmRestarted`), so remembering the answering image lets
    // [iosDeltaRouteFor] refuse up front next time instead of spending another `deltaack`. This also
    // covers a warm restart this daemon never performed (the IDE's own full reload).
    published.getOrNull()?.ack?.takeIf { it.verdict == IosDeltaVerdict.SUPERSEDED }?.let {
      keepIosWarmRestartedImage(documents.absolutePath, imageId)
    }
    val refusal = published.fold(
      onSuccess = { push ->
        push.ack?.verdict?.let { iosDeltaRefusalReason(it) }
          ?: iosDeltaNoVerdictReason(push.taken).takeIf { push.ack == null }
      },
      onFailure = { "it could not be published into the app's Documents (${it.message ?: it.javaClass.simpleName})" },
    )
    if (refusal != null) {
      logger.quiet("hotswan-ios: note — the reload delta did not apply ({}).", refusal)
      return false
    }
    // The ledger read, as on the socket arm. `delta-installed` means the device accepted the image and
    // at least one body reached the registry, not that it survived: a post-settle state-safety revert and
    // a contained reload-attributed crash are recorded only in the health ledger, after the ack. Without
    // this read the host would report "applied" while the device knew better. Best-effort: an
    // unreachable port, an older runtime or a silent ledger yield [IosHealthVerdict.Silent]; only a
    // positive report changes the outcome.
    val read = iosDeltaLedgerVerdict(documents, shippedAtUnixMs, stages, reloadHealth)
    val ledger = read.verdict
    val lateContainment = takeIosLateContainmentNote(documents, read.health, shippedAtUnixMs)
    if (ledger is IosHealthVerdict.Reverted) {
      // The device discarded the install; `false` routes this save to the full reload the message names.
      logger.quiet("hotswan-ios: note — the reload delta did not apply ({}).", ledger.reason)
      lateContainment?.let { logger.quiet("hotswan-ios: note — {}", it) }
      return false
    }
    val stopped = iosCompositionStopped(read.health, shippedAtUnixMs)
    if (stopped != null && !stopped.byThisPush) {
      logger.quiet("hotswan-ios: note — the reload delta did not apply ({}).", stopped.message)
      lateContainment?.let { logger.quiet("hotswan-ios: note — {}", it) }
      return false
    }
    // Installed. The count is the declarations this delta carried: the device proved at least one reached
    // the registry (`delta-installed` is impossible with zero; see the runtime's ZERO_INSTALL) and routing
    // proved the set is exactly what the edit moved.
    logger.quiet(
      "hotswan-ios: reloaded {} instantly ({} update(s), no rebuild needed) (udid={}, bundle={}) " +
        "route=delta",
      base,
      ship.changed.size,
      udidValue,
      bundleValue,
    )
    logger.quiet(
      "hotswan-ios: note — applied by the reload delta ({} B, no relink): {}",
      ship.delta.length(),
      // Not a bare `take(...)`, which would hide names past the limit; see [namedOrSummarised].
      namedOrSummarised(ship.carried),
    )
    // Which files' compiled bodies it delivered, for the IDE's literal keys (offsets into the compiled
    // text): a delta carries every changed file's declarations, not only the saved ones.
    val candidate = (push as? OpStreamPushResult.NotApplicable)?.deltaCandidate
    iosCompiledSourceLines(ship.carried, candidate?.sourceOf.orEmpty(), candidate?.literalKeyDirs.orEmpty())
      .forEach { logger.quiet(it) }
    // If the app threw on the reloaded path and HotSwan contained it, say so right after the success
    // line. The install is real (the registry holds it, and a full reload would not undo the user's own
    // bug), so this is a note beside a green, not instead of one.
    (ledger as? IosHealthVerdict.Contained)?.let { logger.quiet("hotswan-ios: note — {}", it.note) }
    // If the ledger could not be read at all, say that too, beside the same green; otherwise an
    // unreachable device and a device that answered "nothing happened" print the same line. Only a
    // positive report may downgrade a push. A current runtime always answers `0x1D`, so this fires only
    // for an old runtime or a real connectivity failure.
    (ledger as? IosHealthVerdict.Inconclusive)?.let {
      logger.quiet(
        "hotswan-ios: note — the delta was installed, and {}. Nothing here clears this save; if the " +
          "screen looks wrong, rebuild and relaunch.",
        it.why,
      )
    }
    (ledger as? IosHealthVerdict.Silent)?.let {
      logger.quiet(
        "hotswan-ios: note — the delta was installed, but its health ledger could not be read ({}), " +
          "so nothing on the device has confirmed it.",
        it.why,
      )
    }
    lateContainment?.let { logger.quiet("hotswan-ios: note — {}", it) }
    // Ask the device what the composition did with the delta's installs (`HotSwanDeltaPoll` opens a
    // render window around them). Best-effort like the ledger read. Timed as [IosStage.CONFIRM], like the
    // socket arm: it is the same blocking `0x1F` long poll with the `IOS_RENDER_CONFIRM_WAIT_MS` ceiling,
    // which would otherwise hide inside `task=`.
    val deltaRender = iosDeltaPortOrNull(documents)?.let { p ->
      runCatching { stages.time(IosStage.CONFIRM) { deltaRenderConfirm(p) } }.getOrNull()
    }
    val deltaRenderVerdict = iosRenderVerdict(deltaRender)
    // Said in prose too, as on the socket arm, so a delta whose composition never re-ran does not read as
    // a clean "applied".
    val renderCaveat = iosRenderNote(deltaRenderVerdict).takeIf { iosRenderNeedsCaveat(deltaRenderVerdict) }
    // This push's own throw stopped the composition: what it re-ran is on screen and nothing will follow it, which is
    // a caveat on this save as much as a verdict that nothing re-ran.
    val deltaRenderCaveat = listOfNotNull(stopped?.message, renderCaveat).joinToString("; ").ifEmpty { null }
    if (deltaRenderCaveat != null) logger.quiet("hotswan-ios: render check — {}", deltaRenderCaveat)
    if (renderCaveat == null) {
      logger.quiet("hotswan-ios: note — {}", iosRenderNote(deltaRenderVerdict))
    }
    // The socket arm's two state notes, from this arm's own ledger read.
    iosStateResetNote(read.health, shippedAtUnixMs)?.let { logger.quiet("hotswan-ios: note — {}", it) }
    iosUnsaveableStateNote(read.health)?.let { logger.quiet("hotswan-ios: note — {}", it) }
    iosUnadjudicatedNote(deltaRender)?.let { logger.quiet("hotswan-ios: note — {}", it) }
    receipt.mergeIosSimulatorOutcome(
      outcome = ReceiptLegOutcome.INSTANT,
      pushedClasses = ship.carried.size,
      // A host count, unlike the socket arm's device count: the delta wire has no install count, and
      // `delta-installed` attests only that at least one body reached the registry (zero has its own
      // token, `delta-zero-install`). So this is what routing proved the image changes, `ship.changed`;
      // `ReceiptLeg.acceptedClasses` documents the split.
      acceptedClasses = ship.changed.size,
      declinedClasses = 0,
      // The ack proves registry residency, not a render (`HotSwanDeltaVerdict.INSTALLED` is deliberately
      // not spelled `consumed`), the same class of proof as an op-stream `Applied`. `HotSwanDeltaPoll`
      // withholds the verdict until its next settle pass, so a body that threw comes back as
      // `delta-reverted`, but an off-screen composable survives the settle without a pixel moving. So the
      // field comes from the separate render confirm, and `null` (the schema's word for "cannot tell")
      // remains wherever that confirm gives no answer.
      reachedScreen = iosRenderReachedScreen(deltaRenderVerdict),
      renderedClasses = iosRenderedKeyCount(deltaRenderVerdict),
      renderCaveat = deltaRenderCaveat,
      message = "applied by the reload delta (${ship.changed.size} declaration(s), no relink)",
    )
    // The host's record of installed keys. Without it, the next save that reverts this edit would find
    // the manifest back at its baseline and report "reloaded instantly (0 update(s))" over a screen still
    // running the delta's body. The device's `0x13` ledger counts delta installs but truncates at the top
    // 10 and is silent on older runtimes; the host record names keys, so a revert of a delta-installed
    // composable is handled like a revert of a socket-installed one.
    //
    // The session half lets the next save's delta skip carrying these keys again, so it demands more:
    //  - the device must have counted every carried key in: `delta-installed` is a threshold, not a
    //    total, so anything but an exact install-counter delta (a shortfall, an unreadable counter,
    //    another writer in the same window) records nothing and the next save carries the keys again;
    //  - the record must be anchored to this app launch and this Kotlin world, which
    //    [iosSessionInstallsOrNull] refuses without an image token, a container launch stamp and an
    //    answered health ledger.
    keepIosInstalledBlocks(
      documents.absolutePath,
      imageId,
      ship.carried.toSet(),
      session = iosDeltaSessionInstallsOrNull(
        documents = documents,
        imageId = imageId,
        health = read.health,
        carried = ship.carried,
        fingerprints = (push as? OpStreamPushResult.NotApplicable)?.deltaCandidate?.fingerprints.orEmpty(),
        additions = iosCarriedAdditionFingerprints(
          (push as? OpStreamPushResult.NotApplicable)?.deltaCandidate,
          carriedAbsent,
        ),
        installsBefore = installsBefore,
        installsAfter = iosDeltaPortOrNull(documents)?.let { installedBlocks(it) }?.installedStreams,
      ),
    )
    return true
  }

  /**
   * Relocates the staged delivery's cache references, or returns `null` when there was nothing to do.
   *
   * The name set is derived as [buildIosReloadDeltaNow] derives it for a delta, from `deltaCacheRoot` /
   * `deltaStubFrameworkDir`, because both artifacts are relocated against the same closure. Deriving it
   * from the image is wrong: `isAbsoluteBuildPath` is also true of `/usr/lib/libSystem.B.dylib`, so the
   * framework's `/System` and `/usr` references would be rewritten to `@rpath/hotswan-caches/…` too.
   *
   * `null` rather than 0 lets the caller stay silent when nothing was relocated, which is every reload
   * with the shared-world switch off.
   */
  private fun iosRelocateDeliveredFrameworkNow(stagedBundle: File, binaryName: String): Int? {
    // Three distinct outcomes: no cache root, nothing to relocate, and a rewrite. Only the rewrite is
    // announced; the two skips log at `info`, so a disabled leg can still be told apart from a no-op.
    val cacheRoot = deltaCacheRoot.orNull?.asFile
    if (cacheRoot == null) {
      logger.info("hotswan-ios: delivery relocation skipped, this reload has no dynamic-cache root")
      return null
    }
    val names = (
      IosDynamicFrameworkPackaging.cacheDylibsOf(IosDynamicCacheLayout(cacheRoot)) +
        IosDynamicFrameworkPackaging.stubBinariesOf(deltaStubFrameworkDir.orNull?.asFile)
      ).map { it.name }.toSet()
    val rewrites = IosMachOTools.relocateDeliveredFramework(stagedBundle, binaryName, names)
    if (rewrites == 0) {
      logger.info(
        "hotswan-ios: delivery relocation had nothing to do ({} cache name(s) known), which is the " +
          "normal case: only a shared-world link gives this framework an absolute cache reference",
        names.size,
      )
      return null
    }
    return rewrites
  }

  /**
   * Runs the delta build in this task's own action.
   * Returns what it committed, or `null` when nothing was produced.
   *
   * This is sound Gradle: nothing here touches `Task`, `Project` or the execution graph
   * ([buildIosReloadDelta] is a plain function over resolved values, and [iosDynamicCacheDriver] is the
   * construction the standalone `hotswanIosReloadDelta<Target>` task also uses). Up-to-date checks are
   * unaffected (this task is never up to date and the delta task declares no outputs). The
   * configuration cache is unaffected: every input is a lazy property set at configuration time, and
   * [deltaInstallDecls] is a `ValueSource` obtained at execution. The producing tasks stay in the graph
   * through an explicit `dependsOn` at the wiring site.
   *
   * Failure is `null`, never a throw: a delta is an optional accelerator. `runCatching` also covers the
   * property and collection resolution, which [buildIosReloadDelta] cannot see inside.
   */
  internal fun buildIosReloadDeltaNow(decls: List<String>, appLaunchStamp: Long = 0L): IosDeltaBuildOutcome? {
    val relocated = deltaFile.orNull?.asFile ?: return null
    resident?.let { return buildResidentDeltaNow(it, decls, relocated) }
    // The borrow decision, made once before anything is built. A leaf module has no linkable klib
    // closure of its own (the iOS runtime's dependencies are `compileOnly` on purpose), so it builds its
    // delta in the app module's topology: its closure, `deps/` and stubs. The driver, the relocation name
    // set and the `-Xadd-cache` collision check must all agree, so the decision is passed, not
    // re-derived. See [IosBorrowedTopology].
    val topology = iosDeltaTopologyFor(
      registryDir = deltaTopologyRegistry.orNull?.asFile,
      ownCacheRoot = deltaCacheRoot.get().asFile,
      ownKlib = deltaFreshnessInputs.files.firstOrNull { it.exists() },
      ownKlibFiles = deltaKlibFiles.files,
      ownStubFrameworkDir = deltaStubFrameworkDir.orNull?.asFile,
      appLaunchStamp = appLaunchStamp,
    )
    // The borrow's own freshness, which no other witness covers: `deltaFreshnessInputs` is the
    // borrower's klib, there is no task edge to the lender's dynamic cache, and the device's
    // `ClosureMoved` rule cannot see a relocated delta's caches (every reference is `@rpath/…`). A lender
    // rebuilt since the app launched is caught here or nowhere; `null` falls back to the full reload.
    topology.borrowRefusal?.let { refusal ->
      logger.quiet(refusal)
      return null
    }
    topology.borrowedFrom?.let { logger.quiet(iosBorrowedTopologyNote(it)) }
    // Captured rather than returned: see [IosDynamicCacheDriver.onKonanMillis]. Written on the Gradle
    // worker thread that runs the build and read after it returns, so no publication concern.
    var konanMillis: Long? = null
    val bytes = runCatching {
      buildIosReloadDelta(
        decls = decls,
        cacheRoot = topology.cacheRoot,
        stubFrameworkDir = topology.stubFrameworkDir,
        relocated = relocated,
        subdir = IosCacheRelocation.DEFAULT_SUBDIR,
        signingIdentity = "-",
        // This reload already answered the supersession question in [iosDeltaRouteFor], against the very
        // container it ships into, so the standalone task's token-based re-derivation is not needed.
        alreadyRefused = null,
        newDriver = {
          iosDynamicCacheDriver(
            appKlibFiles = deltaFreshnessInputs.files,
            klibFiles = topology.klibFiles,
            cacheRoot = topology.cacheRoot,
            targetName = deltaTargetName.get(),
            stubFrameworkDir = topology.stubFrameworkDir,
            konanHome = null,
            backendThreads = deltaBackendThreads.orNull,
            archiveExtractRoot = File(temporaryDir, "hotswan-delta-included"),
            info = { logger.info(it) },
            log = { logger.info(it) },
            depsView = topology.depsView,
            onKonanMillis = { konanMillis = it },
          )
        },
        quiet = { logger.quiet(it) },
      )
    }.getOrElse { failure ->
      logger.quiet("HotSwan iOS: no reload delta produced — ${iosReloadDeltaBuildFailureReason(failure)}")
      null
    } ?: return null
    return IosDeltaBuildOutcome(
      delta = relocated,
      producedBytes = bytes,
      absence = iosReloadDeltaAbsence(relocated),
      // Fail closed: resolving a `ConfigurableFileCollection` is I/O the pure routing cannot see inside,
      // so a throw must refuse rather than read as "nothing is newer".
      staleInput = runCatching { iosDeltaStaleInputOrNull(relocated, deltaFreshnessInputs.files) }
        .getOrElse { "its compile inputs could not be listed (${it.javaClass.simpleName})" },
      konanMillis = konanMillis,
    )
  }

  /**
   * The delta built from the resident unit's klib: the same build, relocation and publish as the
   * module's, with the unit as the root of the closure and the closure the installed caches were built
   * over (kept with the snapshot, since the compile's argv lacks the platform klibs konanc adds itself)
   * as the rest. `app/` is on the cache path ([IosCachePurpose.UNIT_RELOAD]) because the unit's one
   * dependency the running app supplies is the module itself.
   */
  private fun buildResidentDeltaNow(record: IosResidentRecord.Compiled, decls: List<String>, relocated: File): IosDeltaBuildOutcome? {
    val argv = IosResidentArgv.read(File(record.installedSidecars, File(IosResidentArgv.RELATIVE_PATH).name))
    val konanHome = argv?.let(IosResidentCompile::konanHomeOf)
    if (argv == null || konanHome == null) {
      logger.quiet("HotSwan iOS: no reload delta produced: the installed build's compiler command line could not be read")
      return null
    }
    val closure = File(record.installedSidecars, IosDynamicCacheDriver.INSTALLED_CLOSURE_NAME).takeIf { it.isFile }
      ?.let { runCatching { it.readLines().filter(String::isNotBlank).map(::File) }.getOrNull() }
    if (closure.isNullOrEmpty()) {
      logger.quiet("HotSwan iOS: no reload delta produced: the installed build kept no klib closure")
      return null
    }
    val unitKlib = File(record.unitKlib)
    val cacheRoot = deltaCacheRoot.get().asFile
    val stubs = deltaStubFrameworkDir.orNull?.asFile
    var konanMillis: Long? = null
    val bytes = runCatching {
      buildIosReloadDelta(
        decls = decls,
        cacheRoot = cacheRoot,
        stubFrameworkDir = stubs,
        relocated = relocated,
        subdir = IosCacheRelocation.DEFAULT_SUBDIR,
        signingIdentity = "-",
        alreadyRefused = null,
        newDriver = {
          iosDynamicCacheDriver(
            appKlibFiles = setOf(unitKlib),
            klibFiles = (closure + File(record.installedKlib)).toSet(),
            cacheRoot = cacheRoot,
            targetName = deltaTargetName.get(),
            stubFrameworkDir = stubs,
            konanHome = konanHome,
            backendThreads = deltaBackendThreads.orNull,
            archiveExtractRoot = File(temporaryDir, "hotswan-resident-included"),
            info = { logger.info(it) },
            log = { logger.info(it) },
            onKonanMillis = { konanMillis = it },
          )
        },
        quiet = { logger.quiet(it) },
        purpose = IosCachePurpose.UNIT_RELOAD,
      )
    }.getOrElse { failure ->
      logger.quiet("HotSwan iOS: no reload delta produced: ${iosReloadDeltaBuildFailureReason(failure)}")
      null
    } ?: return null
    return IosDeltaBuildOutcome(
      delta = relocated,
      producedBytes = bytes,
      absence = iosReloadDeltaAbsence(relocated),
      staleInput = runCatching { iosDeltaStaleInputOrNull(relocated, setOf(unitKlib)) }
        .getOrElse { "its compile inputs could not be listed (${it.javaClass.simpleName})" },
      konanMillis = konanMillis,
    )
  }

  /**
   * Why the resident unit may not reach this simulator's app: [iosResidentImageRefusalFor] for the
   * installed app, then the running process against it. An app installed after it launched still runs
   * the previous build, the state the baseline seed refuses for the same reason
   * ([iosSeedLaunchRefusalOrNull]).
   */
  private fun iosResidentImageRefusal(udidValue: String, bundleValue: String, documents: File): String? {
    val cacheRoot = deltaCacheRoot.orNull?.asFile
      ?: return "resident saves stand on the dynamic-cache topology, which this project turns off"
    // One `simctl get_app_container` answers both the bundle and its link time; a spawn is paid on every
    // resident save.
    val image = installedAppImage(udidValue, bundleValue)
    iosResidentImageRefusalFor(
      hostAppCaches = IosDynamicCacheLayout(cacheRoot).app.listFiles().orEmpty()
        .flatMap { dir -> File(dir, "bin").listFiles().orEmpty().filter { it.name.endsWith(".dylib") } },
      installedBundle = image?.parentFile,
      udid = udidValue,
    )?.let { return it }
    val installedAt = image?.lastModified()?.takeIf { it > 0L } ?: return null
    return iosResidentLaunchRefusal(iosAppLaunchStamp(documents), installedAt)
  }

  /** A resident reload that did not happen: its line for the IDE, and the leg's miss for the receipt. */
  private fun iosResidentUnavailable(receipt: ReloadReceiptLegDraft, reason: String) {
    logger.quiet(IOS_RESIDENT_UNAVAILABLE_HEAD + reason)
    receipt.mergeIosSimulatorOutcome(outcome = ReceiptLegOutcome.FAST_MISS, message = IOS_RESIDENT_UNAVAILABLE_HEAD + reason)
  }

  /**
   * Publishes one delta into the app's `Documents` and waits for the container's verdict.
   *
   *  1. The previous verdict is deleted first (its text kept), so "a verdict file exists" means "a
   *     verdict for this delta exists", the same latch as the framework leg.
   *  2. The name is unique per push: `HotSwanNativeDelta` refuses a path it already mapped
   *     (`ALREADY_LOADED`) and the container refuses a name it already judged.
   *  3. It arrives by rename from a dot-prefixed sibling, which the container's discovery skips, so a
   *     half-written image is never a candidate. A failed rename is a refusal, never a copy to the
   *     final name: the poll could pick up a half-copied file, judge it `delta-malformed` and remember
   *     that name for the life of the process.
   *  4. Previous deltas are removed; nothing else cleans the app's `Documents`, and the container takes
   *     the newest unjudged file anyway.
   */
  private fun shipIosReloadDelta(
    documents: File,
    delta: File,
    base: String,
    stages: IosStageClock,
  ): IosDeltaPush {
    val ackFile = File(documents, HOTSWAN_DELTA_ACK_NAME)
    val staleAck = runCatching { ackFile.takeIf { it.isFile }?.readText() }.getOrNull()
    runCatching { ackFile.delete() }
    stages.time(IosStage.DELTAPUSH) {
      runCatching {
        documents.listFiles { f -> f.isFile && f.name.endsWith(IOS_DELTA_FILE_SUFFIX) }
          ?.forEach { it.delete() }
      }
      val name = "$base-${System.currentTimeMillis()}$IOS_DELTA_FILE_SUFFIX"
      val staging = File(documents, ".stg_$name")
      val destination = File(documents, name)
      staging.delete()
      delta.copyTo(staging, overwrite = true)
      if (!staging.renameTo(destination)) {
        staging.delete()
        // Thrown: the caller turns it into the named "could not be published" refusal (see property 3).
        error(
          "the atomic rename of ${staging.name} onto $name failed; refusing to copy directly to the name " +
            "the app scans, which would let it judge a half-written image",
        )
      }
    }
    // Whether the container ever said it had taken this delta, recorded inside the notice predicate so
    // the sentence the developer reads and the wait the host spent agree on what the device said.
    var taken = false
    val ack = stages.time(IosStage.DELTAACK) {
      awaitContainerAck(
        staleText = staleAck,
        timeoutMs = IOS_DELTA_ACK_TIMEOUT_MS,
        pollIntervalMs = IOS_DELIVERY_ACK_POLL_MS,
        now = System::currentTimeMillis,
        sleep = { Thread.sleep(it) },
        read = { ackFile.takeIf { f -> f.isFile }?.let { f -> runCatching { f.readText() }.getOrNull() } },
        parse = ::parseDeltaAck,
        working = { text -> iosIsDeltaPendingNotice(text).also { if (it) taken = true } },
        workingGraceMs = IOS_DELTA_PENDING_GRACE_MS,
      )
    }
    return IosDeltaPush(ack = ack, taken = taken)
  }

  /**
   * What `xcrun simctl` says about one simulator now, asked only after a delivery failed (see
   * [deliverToSimulator]). A failed `simctl list` is [IosSimStatus.Undetermined], not "not booted":
   * inventing a state would hide a real error (no Xcode, a timeout) behind a wrong remedy, so the
   * caller keeps the original hard failure.
   */
  private fun simulatorStatus(udidValue: String): IosSimStatus {
    val listed = runProcess(listOf("xcrun", "simctl", "list", "devices", udidValue), timeoutSec = 30)
    if (listed.exit != 0) return IosSimStatus.Undetermined
    return parseSimulatorState(listed.out, udidValue)
      ?.let { IosSimStatus.Known(it) }
      ?: IosSimStatus.Absent
  }

  /**
   * The dependency modules' op-stream manifests that exist, sorted by absolute path: the union of the
   * configuration-time [dependencyManifestFiles] walk and the execution-time [resolvedCompileGraphs]
   * closure. The resolved graph is authoritative; the walk is kept as a fall-back for builds where the
   * graph is unavailable. A union can only add modules, the safe direction for the gate.
   *
   * The own module's manifest is excluded ([pushOpStreamReloadOverSocket] receives it as
   * [manifestFile]). This list form serves the baseline promotion, which must run for whatever modules
   * it can see; the push path uses [dependencyManifestResolution], where a resolution failure is a
   * verdict.
   */
  // `internal` so `IosResolvedGraphModuleSetTest` can drive the resolution on a real task instance.
  internal fun resolvedDependencyManifests(): List<File> = dependencyManifestResolution().files

  /**
   * The dependency-manifest set plus the failures that shrank it: the fail-closed half of the
   * cross-module wiring.
   *
   * A failure in any of the three resolutions (the [dependencyManifestFiles] walk, the
   * [resolvedCompileGraphs] closure, this module's own manifest path) narrows the module set the gate is
   * computed over. It is reported as a note on the [IOS_DIAGNOSTIC_NOTE_HEAD] channel (`quiet`, excluded
   * from failure-reason picking), and the caller refuses the fast path
   * ([dependencyManifestRefusalReason]): a dropped module's declarations are in neither the gate's
   * `current` set nor its baseline, so an edit to it would pass vacuously. The warm-restart copy relinks
   * the whole graph and is correct regardless.
   *
   * Only a thrown exception is a failure. An unset [manifestFile] or an empty [resolvedCompileGraphs] is
   * the ordinary single-module or unwired shape, which is why `own` goes through the same `attempt`
   * helper while a legitimately null own path is not recorded.
   */
  internal fun dependencyManifestResolution(
    /** Sink for the drop notes; `logger.quiet` by default, injectable so tests can assert the notes. */
    note: (String) -> Unit = { logger.quiet(it) },
  ): IosDependencyManifests {
    val failures = ArrayList<String>()
    fun <T> attempt(what: String, fallback: T, block: () -> T): T = runCatching(block).getOrElse { failure ->
      val detail = "$what: ${failure.javaClass.simpleName}" + (failure.message?.let { ": $it" } ?: "")
      failures += detail
      note(IOS_DIAGNOSTIC_NOTE_HEAD + dependencyManifestDropNote(detail))
      fallback
    }
    val fromWalk = attempt("the configuration-time dependency walk", emptyList<File>()) {
      dependencyManifestFiles.files.toList()
    }
    val fromGraph = attempt("the resolved iOS-sim compile graph", emptyList<File>()) {
      val roots = resolvedCompileGraphs.orNull.orEmpty()
      if (roots.isEmpty()) {
        emptyList()
      } else {
        val byPath = manifestByProjectPath.getOrElse(emptyMap())
        projectPathsFromResolvedGraphs(roots).mapNotNull { byPath[it] }.map(::File)
      }
    }
    val own = attempt("this module's own manifest path", null as String?) {
      manifestFile.orNull?.asFile?.absolutePath
    }
    return IosDependencyManifests(
      files = (fromWalk + fromGraph)
        .filter { it.isFile && it.absolutePath != own }
        .distinctBy { it.absolutePath }
        .sortedBy { it.absolutePath },
      failures = failures,
    )
  }

  /**
   * Atomically promotes the gate baseline for the next reload: one shard per manifest in the set this
   * task reads ([manifestFile] + [resolvedDependencyManifests]). Called only right after a successful
   * framework copy, for the simulator that copy went to. Best-effort: a failure never breaks the reload.
   *
   * It must span the same manifest set the gate reads: promoting only the own module's declarations
   * while the gate compares the cross-module union would leave every dependency declaration permanently
   * `added`, so the fast path could never be taken again. The copy relinks the whole dependency graph,
   * so recording every module is also the truth about what the device runs.
   *
   * Each shard records exactly its own manifest's declarations and lives next to it
   * ([BASELINE_SHARD_FILE_NAME]), so this delivery also seeds the shard a dependency module's own reload
   * task reads (the task the IDE routes a dependency-module edit to). The union of the shards is what
   * the entry module's gate sees.
   *
   * The promote is unconditional (it is the socket fast path's only seeding point), but each shard's
   * [BASELINE_UNCONSUMED_SUFFIX] sidecar records per simulator whether the delivery was loaded:
   * `consumed = false` merges [udidValue] into it, so [pushOpStreamReloadOverSocket] refuses the
   * nothing-changed instant success and the next full reload re-delivers; `consumed = true` clears this
   * simulator's record (touching nothing if none exists). [consumed] is `true` only for an
   * [IosDeliveryProof.Consumed]: an ack of `consumed`, or the presence marker on a runtime that predates
   * the ack. `entry-missing` / `entry-threw` / `embed-failed` and a silent ack-capable container arrive
   * as `false`.
   */
  // `internal` so `IosResolvedGraphModuleSetTest` can drive the promotion on a real two-project task
  // graph.
  internal fun promoteBaselineFingerprint(
    containerId: String?,
    udidValue: String,
    consumed: Boolean,
    /**
     * Sink for promotion-failure notes; `logger.quiet` by default (the level that survives the IDE's
     * `-q`), injectable so a failed write is assertable.
     */
    note: (String) -> Unit = { logger.quiet(it) },
    /**
     * The launch that loaded this promote's delivery ([iosContainerLaunchStamp]), recorded so the gate
     * can tell whether the app still runs it ([baselineLaunchWitnessed]). Null when nothing was delivered.
     */
    launchStamp: Long? = null,
    /** Where and in which launch this full reload's delivery runs; null for a seed, or when unknown. */
    origin: FullBaselineOrigin? = null,
  ) {
    runCatching {
      // Same invariant as the push: with no readable own manifest, do nothing rather than promote a
      // dependency-only baseline, which would omit the entry module's declarations so an edit to one is
      // never `modified`, a silent-stale that never heals.
      val own = manifestFile.orNull?.asFile?.takeIf { it.isFile } ?: return
      baselineFingerprintFile.orNull?.asFile
        ?.let { promoteBaselineShard(it, own, containerId, udidValue, consumed, note, launchStamp, origin = origin) }
      for (dependency in resolvedDependencyManifests()) {
        val shard = dependency.parentFile?.let { File(it, BASELINE_SHARD_FILE_NAME) } ?: continue
        promoteBaselineShard(shard, dependency, containerId, udidValue, consumed, note, launchStamp, origin = origin)
      }
    }.onFailure {
      // Best-effort (a promote failure must never break a delivery that already succeeded), but not
      // invisible: a lost `.unconsumed` record re-enables the `Applied(0)` green promote-with-retry
      // exists to block, and a lost shard makes the next reload re-flag every declaration.
      note(IOS_DIAGNOSTIC_NOTE_HEAD + baselinePromotionFailureNote(null, it))
    }
  }

  /**
   * Writes [manifest]'s own `reloadableDecls` (`key → fp`) into [shard] and merges this simulator's
   * app-container record into its `<shard>.container` sidecar. Temp-then-rename keeps the shard from
   * being observed half-written.
   *
   * Write order: shard, then container sidecar, then the `<shard>`[BASELINE_UNCONSUMED_SUFFIX] retry
   * record. A mid-write failure therefore leaves at most a newer shard without its records (which
   * [baselineTrustedForContainer] trusts), never a record pointing at a shard that was not updated.
   * Records are merged per simulator, not overwritten: with two booted simulators, overwriting would
   * make each delivery invalidate the other's record. On [consumed] the retry record is cleared for this
   * simulator only, and the filesystem is untouched when nothing was recorded.
   *
   * Both sidecars go through [atomicWriteText], because `writeText` truncates first and an empty
   * `.unconsumed` reads as "nothing pending", re-enabling the zero-update `Applied(0)` success over a
   * payload nothing loaded. The read-modify-write is serialised by [withBaselineShardLock] (an in-JVM
   * monitor plus an OS file lock): one shard has several writers, since this delivery promotes every
   * dependency module's shard while that module's own reload task promotes the same file, in parallel
   * under `--parallel` or across two Gradle invocations (IDE and CLI).
   *
   * The `runCatching` keeps a promote from breaking a delivery that already succeeded; its `onFailure`
   * reports the failure.
   */
  private fun promoteBaselineShard(
    shard: File,
    manifest: File,
    containerId: String?,
    udidValue: String,
    consumed: Boolean,
    note: (String) -> Unit,
    launchStamp: Long?,
    /**
     * The module's live manifest, which names the delta derivation's base file. [manifest] is only the
     * content to promote: a seed passes the pre-build snapshot or the installed-build copy there, so the
     * base's name must not be derived from it.
     */
    liveManifest: File = manifest,
    /**
     * Recorded beside the delta base, or cleared: a seed's base is the installed build, true in every
     * launch, while a full reload's is true only in the launch that loaded it.
     */
    origin: FullBaselineOrigin? = null,
  ) {
    runCatching {
      // `key → fp` plus the `@sig:key → sigFp` rows ([baselineShardRows]), which let the gate tell "the
      // body moved" from "only the signature moved", plus the promotion set from the manifest's sibling
      // `op-stream-promotion-set.json` (written by the same compile). All go into the same `body` and
      // atomic rename, so they cannot describe different deliveries.
      val promoted = runCatching {
        parsePromotionSet(File(manifest.parentFile, PROMOTION_SET_FILE_NAME).readText())
      }.getOrDefault(emptyList())
      val fingerprints = baselineShardRows(
        runCatching { parseReloadableDecls(manifest.readText()) }.getOrDefault(emptyList()),
        promoted = promoted,
      )
      // The exact bytes this promote publishes, digested for the container record below. Taken from the
      // string that is written, not re-read, so the record never names another writer's content.
      val body = EmittedClassFingerprint.serialize(fingerprints)
      shard.parentFile?.mkdirs()
      withBaselineShardLock(shard, note = note) {
        atomicWriteText(shard, body)
        // Every later delta must name each declaration that differs from this baseline, not from the
        // last compile (the device refuses a delta that carries less), so the full-baseline manifest is
        // written here together with the shard. See [FULL_BASELINE_MANIFEST_SUFFIX].
        runCatching {
          val fullBaseline = File(liveManifest.parentFile, liveManifest.name + FULL_BASELINE_MANIFEST_SUFFIX)
          atomicWriteText(fullBaseline, manifest.readText())
          val originFile = iosFullBaselineOriginFile(liveManifest)
          if (origin != null) atomicWriteText(originFile, formatFullBaselineOrigin(origin)) else originFile.delete()
        }.onFailure {
          // Not fatal to the promote, but a delta derived against an older delivery carries too little
          // and the device refuses it, so the failure is reported where it happened.
          note(
            IOS_DIAGNOSTIC_NOTE_HEAD + "the delta base beside ${liveManifest.name} could not be written " +
              "(${it.javaClass.simpleName}: ${it.message}), so the next delta may be derived against an older delivery",
          )
        }
        if (containerId != null) {
          val sidecar = File(shard.parentFile, "${shard.name}$BASELINE_CONTAINER_SUFFIX")
          val existing = sidecar.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
          atomicWriteText(
            sidecar,
            mergeContainerRecord(existing, udidValue, containerId, baselineShardDigest(body)),
          )
          // Which launch the shard describes, tied to the same digest: see [baselineLaunchWitnessed].
          val launchSidecar = File(shard.parentFile, "${shard.name}$BASELINE_LAUNCH_SUFFIX")
          val existingLaunch = launchSidecar.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
          atomicWriteText(
            launchSidecar,
            mergeLaunchRecord(existingLaunch, udidValue, baselineShardDigest(body), launchStamp),
          )
        }
        val retryRecord = File(shard.parentFile, "${shard.name}$BASELINE_UNCONSUMED_SUFFIX")
        val existingRetry = retryRecord.takeIf { it.isFile }
          ?.let { runCatching { it.readText() }.getOrNull() }
        if (consumed) {
          when (val remaining = clearedUnconsumedRecord(existingRetry, udidValue)) {
            // this simulator was never recorded: leave the file (or its absence) alone
            existingRetry -> Unit
            // last pending simulator cleared: the sidecar disappears entirely
            null -> retryRecord.delete()
            else -> atomicWriteText(retryRecord, remaining)
          }
        } else {
          atomicWriteText(retryRecord, mergeUnconsumedRecord(existingRetry, udidValue))
        }
      }
    }.onFailure {
      // A shard or sidecar write can fail (read-only build dir, no space, permissions), and a dropped
      // `.unconsumed` record hands the next no-change reload an `Applied(0)` green over a payload
      // nothing loaded. Reported as a `quiet` diagnostic note: the framework was delivered, so this is a
      // note, not a failed build.
      note(IOS_DIAGNOSTIC_NOTE_HEAD + baselinePromotionFailureNote(shard, it))
    }
  }

  /**
   * Seeds the gate baseline from the build this simulator has installed, so a session's first save does
   * not need a full leg (a full leg is a warm restart, which ends the delta tier for the process).
   *
   * A seed claims only that the installed app was built from this source tree, whose compile wrote the
   * manifest it seeds from; the shard is what that build's full leg would have written.
   * [iosBaselineSeedSource] admits a manifest only when it provably predates the link of the image this
   * simulator runs ([installedAppBundleStampMillis]); the edited module's live manifest never does, which
   * is why the IDE leaves a [PREBUILD_MANIFEST_SUFFIX] snapshot. Refusing costs one full leg; guessing
   * costs a green over a stale screen.
   *
   * It never advances a shard the gate can already read ([iosBaselineShardIsSeedable]), records the shard
   * as `consumed = true`, and costs a `simctl` spawn only while a shard is empty or a snapshot is on disk
   * (memoised by [installedAppImage]). Best-effort: a failed seed never breaks a reload.
   */
  internal fun seedBaselineFromInstalledBuild(
    documents: File,
    udidValue: String,
    bundleValue: String,
    /** Sink for the one-line report + any promotion-failure note. See [promoteBaselineFingerprint]. */
    note: (String) -> Unit = { logger.quiet(it) },
    /**
     * When the image this simulator runs was linked; injectable for tests. Production is
     * [installedAppBundleStampMillis].
     */
    installedAtMillis: (String, String) -> Long? = ::installedAppBundleStampMillis,
  ) {
    runCatching {
      val containerId = documents.parentFile?.name
      // Same invariant as the promote: with no readable own manifest, do nothing rather than seed a
      // dependency-only baseline that omits this module's declarations.
      val own = manifestFile.orNull?.asFile?.takeIf { it.isFile } ?: return
      val pairs = buildList {
        baselineFingerprintFile.orNull?.asFile?.let { add(it to own) }
        for (dependency in resolvedDependencyManifests()) {
          dependency.parentFile?.let { add(File(it, BASELINE_SHARD_FILE_NAME) to dependency) }
        }
      }
      fun readOrNull(file: File): String? =
        file.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
      val seedable = pairs.filter { (shard, _) ->
        iosBaselineShardIsSeedable(
          shardText = readOrNull(shard),
          sidecarText = readOrNull(File(shard.parentFile, "${shard.name}$BASELINE_CONTAINER_SUFFIX")),
          udid = udidValue,
          containerId = containerId,
          launchText = readOrNull(File(shard.parentFile, "${shard.name}$BASELINE_LAUNCH_SUFFIX")),
          currentLaunchStamp = iosContainerLaunchStamp(documents),
        )
      }
      // The install's link time is asked when a shard is empty, and in this branch when a snapshot is on
      // disk; both go through [installedAppImage], whose memo answers without a spawn after the first save.
      if (seedable.isEmpty()) {
        // A pre-build snapshot is on disk after every save whose reload compiled, but only the first
        // compile after an install takes one that proves what the installed build contains. Keep it as
        // the installed-build copy before it is dropped below, or a later relaunch has nothing to re-seed
        // this module from.
        val snapshotted = pairs.map { it.second }
          .filter { File(it.parentFile, it.name + PREBUILD_MANIFEST_SUFFIX).isFile }
        if (snapshotted.isNotEmpty()) {
          installedAtMillis(udidValue, bundleValue)?.let { installedAt ->
            for (manifest in snapshotted) keepIosInstalledBuildManifestIfProven(manifest, installedAt)
          }
        }
        // Every shard is seeded, so no snapshot can be consulted on this run, and a leftover one would
        // block the next install's. See [dropIosPreBuildManifestSnapshot].
        for ((_, manifest) in pairs) dropIosPreBuildManifestSnapshot(manifest)
        return
      }
      // Not `?: return`: a seed was wanted and did not happen, and the session's first structural save
      // is about to pay a full leg for it, so say so.
      val installedAt = installedAtMillis(udidValue, bundleValue)
        ?: run {
          note(IOS_DIAGNOSTIC_NOTE_HEAD + iosBaselineSeedRefusal(seedable.first().second, 0L).orEmpty())
          return
        }
      // The running process. `installedAt` is the link time of the build in the app container; it says
      // nothing about the build the app is executing, and `simctl install` does not relaunch. See
      // [iosSeedLaunchRefusalOrNull], including why a missing witness abstains instead of refusing.
      iosSeedLaunchRefusalOrNull(iosAppLaunchStamp(documents), installedAt)?.let { refusal ->
        note(IOS_DIAGNOSTIC_NOTE_HEAD + refusal)
        return
      }
      // Every module whose installed build is provable right now keeps its copy, seeded or not: a module
      // trusted today may have its shard dropped by tomorrow's relaunch.
      val seedableManifests = seedable.map { it.second }.toSet()
      for ((_, manifest) in pairs) if (manifest !in seedableManifests) keepIosInstalledBuildManifestIfProven(manifest, installedAt)
      val seeded = mutableListOf<String>()
      // Refusals are reported once below rather than per shard, so the one that matters is not buried.
      val refused = mutableListOf<String>()
      for ((shard, manifest) in seedable) {
        val source = iosBaselineSeedSource(manifest, installedAt)
        if (source == null) iosBaselineSeedRefusal(manifest, installedAt)?.let { refused += it }
        if (source != null) {
          promoteBaselineShard(shard, source, containerId, udidValue, consumed = true, note, launchStamp = null, liveManifest = manifest)
          // …and keeps it, so a relaunch can seed again once the live manifest and the snapshot are gone.
          keepIosInstalledBuildManifest(manifest, source, installedAt)
          // `<module>/build/generated/hotswan-v2/<shard>`: the module dir is four parents up.
          seeded += generatedSidecarModuleName(shard)
        }
        // Single-use (see [PREBUILD_MANIFEST_SUFFIX]) and dropped last, because the promote above may be
        // reading this very file. Dropped whether used or refused, so a later reload never reads it: its
        // mtime would no longer prove "the last compile before the install".
        runCatching {
          val snapshot = File(manifest.parentFile, manifest.name + PREBUILD_MANIFEST_SUFFIX)
          File(snapshot.parentFile, snapshot.name + PREBUILD_STAMP_SUFFIX).delete()
          snapshot.delete()
        }
      }
      if (seeded.isNotEmpty()) note(IOS_DIAGNOSTIC_NOTE_HEAD + iosBaselineSeedNote(seeded, installedAt))
      // A wanted seed that did not happen costs the session's first structural save a full leg, so the
      // refusals are reported too.
      for (refusal in refused.distinct()) note(IOS_DIAGNOSTIC_NOTE_HEAD + refusal)
    }.onFailure {
      // Best-effort but never invisible. A seed that did not happen only costs the full leg this reload
      // would have taken anyway, so this is a note, not a failure.
      note(IOS_DIAGNOSTIC_NOTE_HEAD + baselinePromotionFailureNote(null, it))
    }
  }

  /**
   * When the app image this simulator runs for [bundleValue] was linked (epoch millis), or `null` when
   * that cannot be established. `simctl get_app_container <udid> <bundle> app` gives the installed
   * `.app` and [iosAppBundleImage] picks its Mach-O, whose mtime is the link time (`simctl install` keeps
   * it; see [iosBaselineSeedSource] for why the directory's own mtime is the wrong clock). Every failure
   * yields `null`, which seeds nothing.
   */
  private fun installedAppBundleStampMillis(udidValue: String, bundleValue: String): Long? =
    installedAppImage(udidValue, bundleValue)?.lastModified()?.takeIf { it > 0L }

  /**
   * The Mach-O of the app installed on [udidValue], whose mtime is its link time; `null` when it cannot
   * be found. Answered from the daemon's memo while the image it names still proves itself
   * ([iosAppImageMemoOrNull]).
   */
  private fun installedAppImage(udidValue: String, bundleValue: String): File? {
    iosAppImageMemoOrNull(udidValue, bundleValue)?.let { return it.image }
    val result = runProcess(
      listOf("xcrun", "simctl", "get_app_container", udidValue, bundleValue, "app"),
      timeoutSec = 30,
    )
    if (result.exit != 0) return null
    val path = result.out.trim().takeIf { it.isNotEmpty() } ?: return null
    val bundle = File(path).takeIf { it.isDirectory } ?: return null
    return iosAppBundleImage(bundle)?.also { keepIosAppImageMemo(udidValue, bundleValue, it) }
  }

  /**
   * Where this full reload's delivery runs, for the next compile's delta derivation
   * ([iosRelaunchDeltaBaseOrNull]). Only while the launch witness is on, the one switch under which the
   * gate re-seeds after a relaunch; off, the derivation must agree with a gate that trusts the full
   * reload's shard, and the `simctl` read is skipped.
   */
  private fun fullBaselineOriginOrNull(documents: File, udidValue: String, bundleValue: String): FullBaselineOrigin? {
    if (!iosBaselineLaunchWitnessEnabled()) return null
    val launch = iosContainerLaunchStamp(documents).takeIf { it > 0L } ?: return null
    val image = installedAppImage(udidValue, bundleValue) ?: return null
    return FullBaselineOrigin(documents.path, launch, image.path)
  }

  /** Last-resort bundle-id auto-detect: scan the project for a single `.xcodeproj` app id. */
  private fun autodetectBundleIdOrNull(): String? {
    val root = projectRootPath.orNull?.let { File(it) }?.takeIf { it.isDirectory } ?: return null
    val id = autodetectBundleId(root) ?: return null
    logger.lifecycle("hotswan-ios: auto-detected iOS bundle id `$id` from the project's .xcodeproj.")
    return id
  }
}

//
// Reducing N simulators into one receipt leg. `HotReloadIosTask.deliverLegs` reaches a terminal decision
// for each selected `iossim:` UDID, while a receipt leg is per task; these two pure functions are how the
// many become one.
//

/**
 * Worst-wins: the outcome a leg publishes when its simulators disagreed. A receipt is read as the
 * verdict on the whole reload, so one simulator's success must never speak for another's failure:
 *
 *  - [ReceiptLegOutcome.UNCONSUMED] beats [ReceiptLegOutcome.DELIVERED]: a simulator where nothing
 *    loaded the payload is stale whatever its sibling did (like the IDE's `IosSimVerdicts.mixed`).
 *  - [ReceiptLegOutcome.FAST_MISS] beats [ReceiptLegOutcome.INSTANT]: the IDE keys its full reload on
 *    the miss, so a swallowed miss is a full reload that never runs.
 *  - [ReceiptLegOutcome.FAILED] beats everything.
 *
 * [ReceiptLegOutcome.UNKNOWN] is a fresh draft's initial state, so the first real outcome displaces it.
 * [ReceiptLegOutcome.NO_CLASSES] (a proven zero-update) is the least a simulator can report and ranks
 * just above it. Outcomes outside the iOS vocabulary cannot be produced here but rank just below
 * [ReceiptLegOutcome.FAILED], so a new outcome is never buried under a green; the `when` is exhaustive
 * so a new constant breaks the build here.
 */
internal fun worseIosOutcome(a: ReceiptLegOutcome, b: ReceiptLegOutcome): ReceiptLegOutcome =
  if (iosOutcomeSeverity(b) > iosOutcomeSeverity(a)) b else a

private fun iosOutcomeSeverity(outcome: ReceiptLegOutcome): Int = when (outcome) {
  ReceiptLegOutcome.UNKNOWN -> 0
  ReceiptLegOutcome.NO_CLASSES -> 1
  ReceiptLegOutcome.INSTANT -> 2
  ReceiptLegOutcome.DELIVERED -> 3
  ReceiptLegOutcome.FAST_MISS -> 4
  ReceiptLegOutcome.UNCONSUMED -> 5
  ReceiptLegOutcome.APPLIED,
  ReceiptLegOutcome.NOTHING_APPLIED,
  ReceiptLegOutcome.PARTIAL,
  ReceiptLegOutcome.RESTART_REQUIRED,
  ReceiptLegOutcome.UNRECOGNIZED,
  -> 6
  ReceiptLegOutcome.FAILED -> 7
}

/**
 * Folds one simulator's terminal decision into the leg-wide draft.
 *
 * - outcome: [worseIosOutcome].
 * - counts: max, never sum. Every simulator receives the same edit, so summing would report a 3-update
 *   edit on two simulators as 6 accepted classes.
 * - message and reachedScreen describe the simulator whose outcome won, so they are adopted only when
 *   this simulator is at least as severe as everything before it (ties go to the later simulator). That
 *   keeps `reachedScreen = false` from being overwritten by a sibling that did render. A blank [message]
 *   never clears a recorded one.
 */
internal fun ReloadReceiptLegDraft.mergeIosSimulatorOutcome(
  outcome: ReceiptLegOutcome,
  pushedClasses: Int = 0,
  acceptedClasses: Int = 0,
  declinedClasses: Int = 0,
  reachedScreen: Boolean? = null,
  renderedClasses: Int? = null,
  renderCaveat: String? = null,
  message: String = "",
) {
  val previous = this.outcome
  this.outcome = worseIosOutcome(previous, outcome)
  this.pushedClasses = maxOf(this.pushedClasses, pushedClasses)
  this.acceptedClasses = maxOf(this.acceptedClasses, acceptedClasses)
  this.declinedClasses = maxOf(this.declinedClasses, declinedClasses)
  if (iosOutcomeSeverity(outcome) >= iosOutcomeSeverity(previous)) {
    if (reachedScreen != null) this.reachedScreen = reachedScreen
    // Adopted with `reachedScreen` from the same simulator, never reduced with `max`: the max of two
    // simulators' render counts would be a number no device reported. Null keeps the winner's value.
    if (renderedClasses != null) this.renderedClasses = renderedClasses
    if (message.isNotBlank()) this.message = message
  }
  // Any simulator's caveat, whatever its severity, as the prose folds every simulator's `render check`
  // line: a sibling whose composition re-ran cannot vouch for one whose composition did not.
  if (this.renderCaveat == null) this.renderCaveat = renderCaveat
}

//
// The resolved-graph cross-module set. A configuration-time walk over `Configuration.dependencies`
// cannot expand through a sibling evaluated later (its `configurations` container is still empty), so
// it sees direct dependencies only. Resolution configures every participating project, so the resolved
// graph of the iOS simulator `main` compile is the exact, transitive module set.
//

/**
 * Depth-first closure of a resolved dependency graph, collecting the project paths it reaches. Generic
 * over the node type so the traversal is testable without Gradle's `ResolvedComponentResult`;
 * [projectPathsFromResolvedGraphs] is the Gradle adaptor.
 *
 * - [roots] are the graph roots; a root's own path is collected too, so the caller filters its own
 *   module.
 * - [projectPathOf] yields a node's project path, or `null` for an external module.
 * - [identityOf] is the visited-set key: the graph shares nodes and, under dependency substitution, can
 *   present cycles.
 */
internal fun <N : Any> collectProjectPaths(
  roots: List<N>,
  childrenOf: (N) -> List<N>,
  projectPathOf: (N) -> String?,
  identityOf: (N) -> Any = { it },
): Set<String> {
  val paths = sortedSetOf<String>() // deterministic order: it decides the manifest merge order
  val seen = HashSet<Any>()
  val stack = ArrayDeque(roots)
  while (stack.isNotEmpty()) {
    val node = stack.removeLast()
    if (!seen.add(identityOf(node))) continue
    projectPathOf(node)?.let { paths.add(it) }
    stack.addAll(childrenOf(node))
  }
  return paths
}

/**
 * The Gradle project paths reachable in [roots], the resolved graphs of the iOS simulator `main`
 * compiles. Only [ResolvedDependencyResult]s are walked, so a partially resolvable graph still yields
 * what it can reach.
 *
 * A project from an included build can share a `projectPath` with a local one (`:core` in both).
 * `buildTreePath` equals `projectPath` exactly for the current build, so that equality is the "is
 * local" test.
 */
internal fun projectPathsFromResolvedGraphs(roots: List<ResolvedComponentResult>): Set<String> =
  collectProjectPaths(
    roots = roots,
    childrenOf = { component ->
      component.dependencies.filterIsInstance<ResolvedDependencyResult>().map { it.selected }
    },
    projectPathOf = { component ->
      (component.id as? ProjectComponentIdentifier)
        ?.takeIf { runCatching { it.buildTreePath == it.projectPath }.getOrDefault(true) }
        ?.projectPath
    },
    identityOf = { it.id },
  )

/** Gradle task group for the iOS-simulator hot-reload tasks. */
internal const val HOTSWAN_IOS_TASK_GROUP: String = "hotswan v2"

/**
 * File name of the reload container's presence marker that the iOS runtime writes into the app's
 * `Documents` (`hotswan-ios`'s `hotSwanContainerMarkerPath`). Its absence means no container is
 * polling, so a delivered framework will never be `dlopen`ed. A duplicated literal because `hotswan-ios`
 * is a separate Gradle build; [unconsumedDeliveryReport]'s test pins the two together.
 */
internal const val HOTSWAN_CONTAINER_MARKER_NAME: String = "hotswan_v2_container"

/**
 * The `hotswan-ios:` capability handshake, the iOS twin of [HotReloadMarkers.CAPABILITY] and a frozen
 * wire contract.
 *
 * The IDE (`HotReloadService`: `IosOutcomeMarkers`, `parseIosLegSignals`, `iosReportedNothing`) refuses
 * to synthesize a green from an iOS run that exited 0 without a recognizable outcome line, but only when
 * this line was seen: absence has to keep meaning "older Gradle plugin, stay lenient", because the
 * Gradle plugin is pinned per project while the IDE plugin updates independently.
 *
 * Contract (mirrored in the IDE's `IosOutcomeMarkers`):
 *  - emitted once per [HotReloadIosTask] execution (full and link-free tasks alike), as the first
 *    statement of [HotReloadIosTask.deliver], before any work that can throw;
 *  - at `logger.quiet` only: the IDE passes `-q`, so any lower level is invisible;
 *  - pure ASCII: a charset round-trip once mangled U+2014 in the `hotReload:` family;
 *  - the number is a capability generation, not a plugin version. The IDE accepts any generation
 *    `>= 1`, so a future generation can add markers without an IDE change, as long as the line still
 *    matches the `hotswan-ios: markers=<n>` regex.
 *
 * Never re-spell it or lower the number: `markers=0` reads as not capable, and a re-spelling looks
 * pre-handshake to every shipped IDE build. Pinned by `HotReloadIosSignalContractTest`.
 *
 * The line promises that a terminal outcome line follows (`hotswan-ios: delivered `, `… reloaded `,
 * `… instant reload unavailable`, `… fast-path unavailable`, `… delivery NOT consumed`). A new terminal
 * outcome must be added to the IDE's `IosOutcomeMarkers.OUTCOME_HEADS` too, or the IDE reads it as
 * silence. Never emit it from anything but a real reload-task execution.
 */
internal object HotReloadIosMarkers {
  const val CAPABILITY: String = "hotswan-ios: markers=1"
}

/**
 * Head for diagnostic notes that do not change the reload's outcome. `quiet`, so it survives the IDE's
 * `-q`; the `hotswan-ios: ` prefix is what the IDE's live log echo forwards, and the `note` qualifier is
 * what `resolveIosGradleFailureReason` excludes, so a note is never surfaced as the failure reason of an
 * unrelated failing leg. Pinned by tests on both sides.
 */
internal const val IOS_DIAGNOSTIC_NOTE_HEAD: String = "hotswan-ios: note — "

/**
 * Why a resident unit may not reach the installed app, or `null` when it may. The unit compiled against
 * the klib this machine's app cache was built from, and its delta binds into the app cache the running
 * app loaded; konanc checks neither, so a delta built against another build of the module would load
 * beside the real one. They are compared by `LC_UUID`, which relocation and signing keep:
 * [hostAppCaches] must be exactly one dylib, and [installedBundle]'s copy
 * (`Frameworks/hotswan-caches/<name>`) must carry the same.
 */
internal fun iosResidentImageRefusalFor(hostAppCaches: List<File>, installedBundle: File?, udid: String): String? {
  val host = hostAppCaches.singleOrNull()
    ?: return "there is no single app cache on this machine to compare with the installed app (${hostAppCaches.size} found)"
  val bundle = installedBundle?.let { File(it, "Frameworks/${IosCacheRelocation.DEFAULT_SUBDIR}/${host.name}") }
    ?: return "the installed app could not be found on $udid"
  val hostId = IosMachOUuid.of(host) ?: return "the app cache on this machine has no readable LC_UUID (${host.name})"
  val bundleId = IosMachOUuid.of(bundle)
    ?: return "the installed app carries no readable ${host.name}, so it was not built with the dynamic cache"
  return if (hostId == bundleId) {
    null
  } else {
    "the app cache on this machine ($hostId) is not the one the installed app loaded ($bundleId); build and install " +
      "the app once"
  }
}

/**
 * Why a resident delta may not reach the running app although its installed build matches: the process
 * launched before the install, so it still runs the previous build ([iosSeedLaunchRefusalOrNull]'s
 * clocks). Unknown clocks abstain: the `LC_UUID` check already tied the installed app to the snapshot.
 */
internal fun iosResidentLaunchRefusal(launchStamp: Long, installedAtMillis: Long): String? {
  if (launchStamp <= 0L || installedAtMillis <= 0L || launchStamp >= installedAtMillis) return null
  return "the app was installed after it launched (installed at $installedAtMillis, running since $launchStamp), so " +
    "it still runs the build before; relaunch it"
}

/** The head of a resident reload that did not happen; the save then belongs to the Gradle compile. */
internal const val IOS_RESIDENT_UNAVAILABLE_HEAD: String = "hotswan-ios: resident reload unavailable: "

/**
 * Head of the line naming one file an instant push left running an installed body. Kept in lockstep
 * with the IDE's `IOS_INTERPRETED_SOURCE_HEAD` (`HotReloadService.kt`), a separate build, so the literal
 * is duplicated and pinned by a test on each side.
 */
internal const val IOS_INTERPRETED_SOURCE_HEAD: String = "hotswan-ios-interpreted: "

/**
 * Head of the line naming one source file whose compiled bodies a reload delivered, followed by the
 * hash of the text the compile read (the literal key manifest's `sourceHash`, or `-` when no single one
 * says) and the path, or `- *` for carried declarations no manifest names. The IDE moves that file's
 * literal compile baseline only when its own last pushed text hashes the same; otherwise its literal
 * edits take the structural reload. No `hotswan-ios:`, so the tool window never shows it. Mirrored in
 * `HotReloadService.kt`.
 */
internal const val HOTSWAN_COMPILED_SOURCE_HEAD: String = "hotswan-compiled: "

/** One [HOTSWAN_COMPILED_SOURCE_HEAD] line per source file of [carried]. Pure except for the manifest reads. */
internal fun iosCompiledSourceLines(
  carried: Collection<String>,
  sourceOf: Map<String, String>,
  literalKeyDirs: Collection<File>,
): List<String> {
  val sources = carried.mapNotNullTo(sortedSetOf<String>()) { sourceOf[it] }
  val hashes = iosLiteralSourceHashes(literalKeyDirs, sources)
  val lines = sources.map { "$HOTSWAN_COMPILED_SOURCE_HEAD${hashes[it] ?: "-"} $it" }
  return if (carried.any { it !in sourceOf }) lines + "$HOTSWAN_COMPILED_SOURCE_HEAD- *" else lines
}

/**
 * `source -> sourceHash` from the literal key manifests in [dirs] (`source:` on the third line,
 * `sourceHash:` on the fourth), for [sources]. A file two manifests name with different hashes is left
 * out: which one the compile read is unknown (the directory is not a compile output).
 */
internal fun iosLiteralSourceHashes(dirs: Collection<File>, sources: Set<String>): Map<String, String> {
  if (sources.isEmpty()) return emptyMap()
  val seen = HashMap<String, MutableSet<String>>()
  for (dir in dirs) {
    val manifests = dir.listFiles { f -> f.isFile && f.name.endsWith(".keys") } ?: continue
    for (manifest in manifests) {
      val head = runCatching { manifest.bufferedReader().use { r -> List(4) { r.readLine() } } }.getOrNull() ?: continue
      val source = head.getOrNull(2)?.removePrefix("source: ") ?: continue
      val hash = head.getOrNull(3)?.takeIf { it.startsWith("sourceHash: ") }?.removePrefix("sourceHash: ") ?: continue
      if (source in sources) seen.getOrPut(source) { HashSet() } += hash.trim()
    }
  }
  return seen.filterValues { it.size == 1 }.mapValues { it.value.single() }
}

/**
 * The lines naming each file [push] left running an installed body, then the literal state the IDE's
 * fast path reads ([iosLiteralStateLines]); none for an uninstall, which installs nothing.
 */
internal fun iosInterpretedSourceLines(push: OpStreamPushResult.Applied): List<String> =
  if (push.settledByUninstall) emptyList() else push.installedSources.map { IOS_INTERPRETED_SOURCE_HEAD + it } + push.literalState

/**
 * Opens the literal state of the streams an instant push left running: the number of home lines that
 * follow. The state is wholesale (every installed stream, not only this push's), so the IDE replaces
 * what it held. A push that prints none leaves the IDE on its whole-file rule. Kept in lockstep with the
 * IDE's `IOS_LITERAL_STATE_HEAD`.
 */
internal const val IOS_LITERAL_STATE_HEAD: String = "hotswan-ios-literal-state: "

/**
 * One file with installed streams: `<base>` TAB `<path>` TAB `<read>` TAB `<own>` TAB `<blind>`, then a
 * TAB and path per other file whose literals they read as constants. `<base>` is the source hash of the
 * text the streams were compiled from (`-` when no single manifest says). `<read>`, `<own>` and `<blind>`
 * are comma-separated offsets into it: literals read through the overlay, those belonging to the
 * installed declarations' own bodies, and those read as constants. Other files go by path, since two
 * can share the name a key carries. Kept in lockstep with the IDE's `IOS_LITERAL_HOME_HEAD`.
 */
internal const val IOS_LITERAL_HOME_HEAD: String = "hotswan-ios-literal-home: "

/**
 * What the IDE needs to send a literal patch into the [installed] streams, or null when it cannot be
 * told.
 *
 * An interpreted stream reads a literal of its own file under `i:<file>:<offset>`, the offset into the
 * text it was compiled from ([baseHashes]). The IDE keys an edit by its compile baseline, which an
 * instant save re-bases on the saved text, so it can match the two only when their hashes agree. The
 * file's compiled bodies still read offsets into their own compile's text, so the IDE patches only a
 * literal no compiled code reads: one in `<own>`, in a body the stream replaced.
 *
 * Null (the IDE's whole-file rule) when any installed row predates the literal fields or has no source.
 */
internal fun iosLiteralStateLines(installed: List<ReloadableDecl>, baseHashes: Map<String, String>): List<String>? {
  if (
    installed.any {
      it.source == null || it.literalReads == null || it.literalOwn == null || it.blindLiterals == null ||
        it.literalForeign == null
    }
  ) {
    return null
  }
  val homes = installed.groupBy { it.source!! }.toSortedMap()
  val lines = ArrayList<String>(homes.size + 1)
  lines += IOS_LITERAL_STATE_HEAD + homes.size
  for ((path, rows) in homes) {
    val name = path.substringAfterLast('/')
    fun offsets(keys: List<String>): String = keys.asSequence()
      .filter { it.substringBeforeLast(':') == name }
      .mapNotNull { it.substringAfterLast(':').toIntOrNull() }
      .toSortedSet().joinToString(",")
    val reads = rows.flatMap { it.literalReads!! }
    val own = rows.flatMap { it.literalOwn!! }
    val blind = rows.flatMap { it.blindLiterals!! }
    val foreign = rows.flatMap { it.literalForeign!! }.filter { it != path }.toSortedSet()
    lines += IOS_LITERAL_HOME_HEAD + (baseHashes[path] ?: "-") + "\t" + path + "\t" + offsets(reads) + "\t" +
      offsets(own) + "\t" + offsets(blind) + foreign.joinToString("") { "\t" + it }
  }
  return lines
}

/**
 * The session record's form of a stream's literal reads: its keys in order. A body whose keys moved (a
 * line added above it) is re-pushed rather than withheld, since the IDE keys its patches by its current
 * text.
 */
internal fun iosLiteralReadsDigest(reads: List<String>): String = reads.joinToString("\n")

/**
 * [iosLiteralStateLines] for the streams a push left running: the [pushed] rows the device took, and
 * the [sessionStreams] the session record vouches for (withheld because the app already runs them). An
 * install this build does not account for refuses the push first
 * ([iosUnaccountedInstallRefusalOrNull]). Empty when the device refused one ([rejected]), so the IDE
 * keeps its whole-file rule.
 */
internal fun iosLiteralStateOf(
  pushed: Collection<Int>,
  rejected: Collection<String>,
  decls: List<ReloadableDecl>,
  sessionStreams: Set<String>,
  literalKeyDirs: Collection<File>,
): List<String> {
  if (rejected.isNotEmpty()) return emptyList()
  val pushedKeys = pushed.toSet()
  val installed = decls.filter { declKeyToFunKey(it.key) in pushedKeys || it.key in sessionStreams }
  // A stream no row describes would read as "nothing installed there", the one answer that goes stale.
  val described = installed.mapTo(HashSet()) { declKeyToFunKey(it.key) }
  if (!described.containsAll(pushedKeys) || !installed.map { it.key }.containsAll(sessionStreams)) return emptyList()
  val bases = iosLiteralSourceHashes(literalKeyDirs, installed.mapNotNullTo(HashSet()) { it.source })
  return iosLiteralStateLines(installed, bases).orEmpty()
}

/**
 * The files of the pushed [funKeys] the device installed: each key except the [rejected] ones (named as
 * in [OpStreamPushResult.Applied.incidentallyRejected]: a declaration key, or `funKey=<n>`), by its
 * row's `source`. Sorted and distinct.
 */
internal fun installedSourcesOf(funKeys: Collection<Int>, rejected: Collection<String>, decls: List<ReloadableDecl>): List<String> {
  val byFunKey = decls.associateBy { declKeyToFunKey(it.key) }
  val refused = rejected.toSet()
  return funKeys.asSequence()
    .filter { "funKey=$it" !in refused }
    .mapNotNull { byFunKey[it] }
    .filter { it.key !in refused }
    .mapNotNull { it.source }
    .distinct()
    .sorted()
    .toList()
}

/** Whether a resident save may try the instant push, and the ids its streams must stay inside ([iosResidentInstant]). */
internal sealed interface IosResidentInstant {
  data class On(val registeredIds: Set<Int>) : IosResidentInstant

  data class Off(val reason: String) : IosResidentInstant
}

/**
 * The ids the running app registered: those the installed build's snapshot kept, plus the dependency
 * modules' beside their manifests (a resident save compiles only this module, so theirs are the
 * installed ones). This module's live copy is not read: any later module compile rewrites it.
 */
internal fun iosResidentInstant(enabled: Boolean, installedSidecars: File, dependencyManifests: List<File>): IosResidentInstant {
  if (!enabled) {
    return IosResidentInstant.Off("-P${InterpreterCompilerGradlePlugin.PROP_IOS_RESIDENT_INSTANT}=false turns it off")
  }
  val own = File(installedSidecars, EXIT_REGISTRY_IDS_FILE_NAME).takeIf { it.isFile }
    ?.let { runCatching { it.readText() }.getOrNull() }
    ?: return IosResidentInstant.Off(
      "the installed build's snapshot kept no registry ids (it predates them), so what the app registered is unknown; " +
        "the next app build that recompiles this module keeps them",
    )
  val ids = LinkedHashSet(parseRegisteredIds(own))
  for (manifest in dependencyManifests) {
    File(manifest.parentFile ?: continue, EXIT_REGISTRY_IDS_FILE_NAME).takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.let { ids += parseRegisteredIds(it) }
  }
  return IosResidentInstant.On(ids)
}

internal fun iosResidentInstantOffNote(off: IosResidentInstant.Off): String =
  "this resident save rides the reload delta, since its instant push is off: ${off.reason}"

/**
 * The instant push of a resident save did not apply, and its result is not the delta's own input:
 * anything but an `Applied` that carries no delta candidate (a candidate already feeds the delta).
 */
internal fun iosResidentInstantMissed(push: OpStreamPushResult): Boolean =
  push !is OpStreamPushResult.Applied && (push as? OpStreamPushResult.NotApplicable)?.deltaCandidate == null

internal fun iosResidentInstantMissNote(push: OpStreamPushResult): String {
  val reason = when (push) {
    is OpStreamPushResult.NotApplicable -> push.reason
    is OpStreamPushResult.Failed -> push.reason
    is OpStreamPushResult.Applied -> "applied"
  }
  return "this resident save's instant push did not apply ($reason), so it rides the reload delta"
}

/** Why a resident save's streams may not be pushed: ids the installed app lacks, or streams the walk could not read. */
internal fun iosResidentUnregisteredReason(audit: OpStreamIdParityAudit.StreamsResult): String {
  val parts = ArrayList<String>()
  if (audit.audit.unregistered.isNotEmpty()) {
    parts += "${audit.audit.unregistered.size} id(s) the installed app did not register " +
      "(${audit.audit.unregistered.take(OpStreamIdParityAudit.MAX_REPORTED_IDS).joinToString(", ")})"
  }
  if (audit.declined.isNotEmpty()) parts += "${audit.declined.size} stream(s) whose ids could not be read"
  return "the unit's op-streams name ${parts.joinToString(" and ")}, which only a delta can carry"
}

// The stage instrument: per-stage timing for the iOS leg, covering the segments the IDE cannot see
// from outside the Gradle process (the iOS half of Android's `literal fast path: prep=… push=…` line).
//
// Purely diagnostic and machine-only: it changes no verdict, control flow or other line's text. The
// IDE folds it into one `ios reload: …` line and never echoes it (`shouldEchoGradleLine`).

/**
 * Head of the machine-only stage line: `hotswan-ios: stages v=1 start=… task=… …`.
 *
 * `v=1` is a grammar generation, not a plugin version: a newer plugin adds keys and the IDE reads the
 * keys it knows, so the two sides may skew either way. The `hotswan-ios: ` prefix makes the IDE stream
 * it; the IDE excludes it from the tool window and from failure-reason picking
 * (`IosOutcomeMarkers.STAGE_TIMING_PREFIX`). Pure ASCII, like every head here.
 */
internal const val IOS_STAGE_TIMING_HEAD: String = "hotswan-ios: stages "

/** The stage names [IosStageClock] accumulates under. Not all of them appear on every reload. */
internal object IosStage {

  /**
   * Resolving the app's data container: one `xcrun simctl get_app_container` spawn per simulator, or
   * the daemon memo that answers it for free ([takeIosAppContainerMemo]). `container=0ms` is a memo hit;
   * skipped stages have no key at all.
   */
  const val CONTAINER: String = "container"

  /**
   * The reload delta's build ([HotSwanIosReloadDeltaTask]), the one key measured outside this task's
   * action, carried across by [takeIosReloadDeltaStage] so it does not vanish into the IDE's `upstream`
   * composite. Present only when a delta task ran (under `-PhotswanIosDynamicCache=true`); a refusal
   * (nothing named to carry, no cache closure) still reports its own small cost.
   */
  const val DELTA: String = "delta"

  /**
   * The whole socket fast-path attempt, from dependency-manifest resolution to the push and the settle.
   * Never emitted on its own: [PUSH], [SETTLE] and [CONFIRM] are subtracted out of it, and the rest is
   * reported as `gate`, so nothing is double-counted.
   */
  const val FASTPATH: String = "fastpath"

  /** The `0x1B`/`0x1C` socket round trip: the host-side bracket around the device's own install. */
  const val PUSH: String = "push"

  /** The post-push health-ledger read: `IOS_HEALTH_SETTLE_MS` plus the `0x1D`/`0x1E` round trip. */
  const val SETTLE: String = "settle"

  /**
   * The op-stream render confirm: the `0x1F`/`0x20` round trip asking what the composition did with the
   * push, waiting up to [IOS_RENDER_CONFIRM_WAIT_MS] for its gates.
   *
   * Its own key rather than part of [SETTLE], so the fixed settle sleep stays readable, and because its
   * cost is bimodal: about zero on the happy path, the whole budget for an off-screen edit (exactly when
   * the developer is already confused). Subtracted out of `gate` like [PUSH] and [SETTLE].
   */
  const val CONFIRM: String = "confirm"

  /** Full leg only: the `<base>.framework` copy into the simulator's Documents and the atomic rename. */
  const val COPY: String = "copy"

  /** Full leg only: [awaitDeliveryAck]'s poll for the container's `.ack` verdict. */
  const val ACK: String = "ack"

  /**
   * Delta tier only: writing the reload delta into the app's `Documents` (copy plus atomic rename), the
   * twin of [COPY]. A separate key because the two say different things about the reload: a framework
   * on its way to a warm restart, or a small image on its way to a `dlopen` that keeps the process.
   */
  const val DELTAPUSH: String = "deltapush"

  /**
   * Delta tier only: the wait for the container's `.delta.ack` verdict, the twin of [ACK], against
   * [IosDeltaVerdict] and a much shorter deadline ([IOS_DELTA_ACK_TIMEOUT_MS]), because an unacked delta
   * costs this wait on top of the full reload it falls back to.
   */
  const val DELTAACK: String = "deltaack"
}

/**
 * A wall clock per stage, summed across simulators, that records only the stages that ran.
 *
 * A stage nobody entered has no entry and [millis] answers `null`, never `0`: `settle=0ms` would read as
 * "the settle is free", while an absent key reads as "not measured here". Multi-simulator delivery
 * sums, since the line is per task. Timing ends in `finally`, so a stage that throws is still
 * attributed.
 */
internal class IosStageClock(private val nanoTime: () -> Long = System::nanoTime) {

  private val totalNanos = LinkedHashMap<String, Long>()

  /**
   * How much of an inner stage ran while an outer stage's bracket was open, keyed `outer -> inner`. A
   * residual such as `gate` must subtract this, not the inner key's total, because one key can be
   * written inside and outside the bracket (`IosStage.SETTLE` is recorded by the socket arm inside the
   * fast-path bracket and by the delta tier after it closed). Direct nesting only: a grandchild is
   * attributed to its own parent.
   */
  private val nestedNanos = LinkedHashMap<String, LinkedHashMap<String, Long>>()

  /** The brackets currently open, innermost last. */
  private val open = ArrayDeque<String>()

  fun <T> time(stage: String, block: () -> T): T {
    val startedAt = nanoTime()
    open.addLast(stage)
    return try {
      block()
    } finally {
      open.removeLast()
      val elapsed = nanoTime() - startedAt
      totalNanos[stage] = (totalNanos[stage] ?: 0L) + elapsed
      open.lastOrNull()?.let { outer ->
        val inner = nestedNanos.getOrPut(outer) { LinkedHashMap() }
        inner[stage] = (inner[stage] ?: 0L) + elapsed
      }
    }
  }

  /**
   * Attributes [millis] this clock did not measure, for a stage that ran in an upstream task
   * ([IosStage.DELTA]). Accumulates like [time], so the two contributions cannot overwrite each other.
   */
  fun add(stage: String, millis: Long) {
    totalNanos[stage] = (totalNanos[stage] ?: 0L) + millis * 1_000_000L
  }

  /** This stage's accumulated milliseconds, or `null` when it never ran. */
  fun millis(stage: String): Long? = totalNanos[stage]?.let { it / 1_000_000L }

  /** [inner]'s milliseconds that ran while [outer]'s bracket was open, or `null` when none did. */
  fun nestedMillis(outer: String, inner: String): Long? =
    nestedNanos[outer]?.get(inner)?.let { it / 1_000_000L }
}

/**
 * One reload task's stages, as numbers. Every field but [startedAtUnixMs] and [taskMs] is absent when
 * the stage did not run (see [IosStageClock]).
 *
 * @property startedAtUnixMs when the task action began, on the wall clock the IDE stamps `pb.start()`
 *   with. The difference is everything Gradle did before this task ran (launch, configuration, upstream
 *   tasks including the Kotlin/Native compile), which nothing here can split.
 * @property taskMs the whole `@TaskAction` wall, so the reader can see what the named stages do not
 *   cover.
 */
internal data class IosLegStages(
  val startedAtUnixMs: Long,
  val taskMs: Long,
  val deltaMs: Long? = null,
  /**
   * Whether [deltaMs] is already counted inside [taskMs]: a delta built by an upstream task is beside
   * `task`, one built by [IosLazyDeltaBuild] is inside it, and both print as `delta=`. `null` when no
   * delta ran.
   */
  val deltaInsideTask: Boolean? = null,
  /**
   * The `konanc` wall inside [deltaMs], or `null` when not measured. The delta step is dominated by this
   * one compiler invocation, and the driver's own `info` log is dropped by `-q`, so this is the only
   * place the split is visible. Inside, never additional: adding it to `delta` double-counts.
   */
  val deltaKnMs: Long? = null,
  val deltaBytes: Long? = null,
  val containerMs: Long? = null,
  val gateMs: Long? = null,
  val pushMs: Long? = null,
  val settleMs: Long? = null,
  /**
   * The op-stream render confirm's own wall (see [IosStage.CONFIRM]). Absent, never `0`, on every
   * reload that did not ask one.
   */
  val confirmMs: Long? = null,
  val copyMs: Long? = null,
  val ackMs: Long? = null,
  val deltaPushMs: Long? = null,
  val deltaAckMs: Long? = null,
  val firstTaskAtUnixMs: Long? = null,
  val knMs: Long? = null,
  val linkMs: Long? = null,
  val upstreamOtherMs: Long? = null,
  /**
   * How many upstream tasks the attribution was computed from: the split's coverage, not a duration.
   *
   * `firsttask` (and so the IDE's `pre`) is the earliest start among upstream tasks that finished before
   * this one began, because [ReloadReceiptWriter] observes only `TaskFinishEvent`s. A task still running
   * when this task starts is invisible, and the window up to `firsttask` absorbs its head start; this
   * count says how thin the attribution is.
   *
   * Not a member of the IDE's `IOS_STAGE_KEYS` allowlist and must never be: that list is summed and
   * rendered in `ms`, and this is a count.
   */
  val upstreamTasks: Int? = null,
  /**
   * How many upstream tasks were still running when this action began. A count, not a duration. They
   * are excluded from [upstreamTasks] and from `kn`/`link` (a task running beside us is not upstream),
   * but they make the IDE's derived `pre` larger than the overhead it is read as. `null` when none
   * straddled.
   */
  val upstreamStraddle: Int? = null,
  /**
   * How many milliseconds of the IDE's derived `pre` are compile time rather than pre-task overhead: a
   * straddler that began before `firstStart` is invisible to the split, and the window up to
   * `firstStart` swallows the difference. `pre` minus this bounds the real overhead. `null` when nothing
   * straddled or every straddler began inside the window; a 0 would assert something unchecked.
   */
  val preAbsorbedMs: Long? = null,
  /**
   * Whether the session overlay was on for this reload: the kill switch's own witness, so an A/B can
   * tell "the overlay changes nothing" from "the property never reached the daemon".
   */
  val sessionOverlay: Boolean? = null,
  /**
   * How the upstream `compileKotlin*` tasks behind [knMs] finished: executed, from the build cache, or
   * up to date. Counts, so they must never join the IDE's summing `IOS_STAGE_KEYS`. `-q` hides
   * `FROM-CACHE`, so without these the line cannot say whether the compile ran. All three are `null`
   * when no upstream compile outcome was observed: not observed is not "executed".
   */
  val knExecuted: Int? = null,
  val knFromCache: Int? = null,
  val knUpToDate: Int? = null,
)

/**
 * Carries every upstream term of [split] onto this task's own record. One function rather than a
 * hand-written `copy(...)` at the call site, so no field is computed and then dropped.
 * `IosUpstreamSplitCarryTest` fails if the split sets a field this does not carry.
 */
internal fun IosLegStages.withUpstreamFrom(split: IosLegStages): IosLegStages = copy(
  firstTaskAtUnixMs = split.firstTaskAtUnixMs,
  knMs = split.knMs,
  linkMs = split.linkMs,
  upstreamOtherMs = split.upstreamOtherMs,
  upstreamTasks = split.upstreamTasks,
  upstreamStraddle = split.upstreamStraddle,
  preAbsorbedMs = split.preAbsorbedMs,
  knExecuted = split.knExecuted,
  knFromCache = split.knFromCache,
  knUpToDate = split.knUpToDate,
)

/**
 * Splits this build's `upstream` composite (the IDE's `start= − pb.start()`: launch, daemon connect,
 * configuration and every upstream task) into the terms that spend it.
 *
 * Only tasks that ended before this action started are counted: a task running beside us (on a
 * multi-leg save, the Android leg) is not upstream of us.
 *
 * `other` is a residual of the span, not a sum: with `org.gradle.parallel=true` leaf compiles overlap,
 * so summing their walls would exceed the time spent. `kn` and `link` are summed because they are
 * direct `dependsOn` predecessors, strictly sequential with this task and each other. So
 * `kn + link + other` is the task-execution span, and the IDE derives what came before as
 * `firsttask − pb.start()`.
 *
 * All-null when the listener delivered nothing (see `taskWallsSnapshot`): the keys are then absent,
 * the contract for a stage that did not run.
 */
internal fun iosUpstreamSplit(
  taskWalls: Map<String, LongArray>,
  thisTaskPath: String,
  thisTaskStartedAtUnixMs: Long,
  taskOutcomes: Map<String, IosTaskOutcome> = emptyMap(),
): IosLegStages {
  val upstream = taskWalls.asSequence()
    .filter { (path, wall) -> path != thisTaskPath && wall.size == 2 && wall[1] <= thisTaskStartedAtUnixMs }
    .toList()
  // Tasks the filter above excludes: started before this action and not yet finished. Their head start
  // before `firstStart` is compile time that the IDE's `pre` (`firsttask − pb.start()`) would report as
  // client and configuration overhead.
  val straddlers = taskWalls.asSequence()
    .filter { (path, wall) ->
      path != thisTaskPath && wall.size == 2 &&
        wall[0] < thisTaskStartedAtUnixMs && wall[1] > thisTaskStartedAtUnixMs
    }
    .toList()
  if (upstream.isEmpty()) {
    // Still report what was seen: "no upstream task had finished" and "N were still running" are
    // different builds.
    return IosLegStages(
      startedAtUnixMs = 0L,
      taskMs = 0L,
      upstreamStraddle = straddlers.size.takeIf { it > 0 },
    )
  }
  val firstStart = upstream.minOf { it.value[0] }
  // Only a straddler that began before `firstStart` moves the derived `pre`. `null` rather than 0 when
  // none did: "no straddler predates the window" and "nothing straddled" are different facts.
  val preAbsorbed = straddlers.minOfOrNull { it.value[0] }
    ?.let { (firstStart - it).takeIf { d -> d > 0L } }

  // `null` when nothing matched, a number (even zero) when something did: the absence of a task is not
  // a measurement of zero, and the renderer drops a `null` term entirely. The test `a link task that
  // measured zero is still a measurement` fixes the boundary: `isEmpty()`, not `> 0`.
  fun sumOf(match: (String) -> Boolean): Long? {
    val matched = upstream.filter { match(it.key.substringAfterLast(':')) }
    if (matched.isEmpty()) return null
    return matched.sumOf { (it.value[1] - it.value[0]).coerceAtLeast(0L) }
  }
  // Matched on the task name only, so another project's `:core:compileKotlin…` counts too (it is
  // genuinely upstream time). `link…Framework…` is KGP's native link; `compileKotlin…` its compile.
  val kn = sumOf { it.startsWith("compileKotlin") }
  val link = sumOf { it.startsWith("link") && it.contains("Framework") }
  val span = (thisTaskStartedAtUnixMs - firstStart).coerceAtLeast(0L)
  // The residual gets no floor: `kn` sums task walls, so parallel compiles can exceed the span and make
  // this negative, and then no residual exists. Clamping to 0 would break the IDE's identity
  // `upstream = pre + kn + link + upstreamother`; absence says "this instrument cannot say", as `link`
  // does when no link task ran.
  val other = span - (kn ?: 0L) - (link ?: 0L)
  // How the compiles behind `kn` finished, counting only observed outcomes; all null when none was.
  val compileOutcomes = upstream
    .filter { it.key.substringAfterLast(':').startsWith("compileKotlin") }
    .mapNotNull { taskOutcomes[it.key] }
  val outcomesSeen = compileOutcomes.isNotEmpty()
  return IosLegStages(
    startedAtUnixMs = 0L,
    taskMs = 0L,
    firstTaskAtUnixMs = firstStart,
    knMs = kn,
    linkMs = link,
    upstreamOtherMs = other.takeIf { it >= 0L },
    upstreamTasks = upstream.size,
    upstreamStraddle = straddlers.size.takeIf { it > 0 },
    preAbsorbedMs = preAbsorbed,
    knExecuted = compileOutcomes.count { it == IosTaskOutcome.EXECUTED }.takeIf { outcomesSeen },
    knFromCache = compileOutcomes.count { it == IosTaskOutcome.FROM_CACHE }.takeIf { outcomesSeen },
    knUpToDate = compileOutcomes.count { it == IosTaskOutcome.UP_TO_DATE }.takeIf { outcomesSeen },
  )
}

/** The one line, from the one record, so the wire and the numbers cannot disagree. */
internal fun iosLegStagesLine(stages: IosLegStages): String = buildString {
  append(IOS_STAGE_TIMING_HEAD).append("v=2")
  append(" start=").append(stages.startedAtUnixMs)
  append(" task=").append(stages.taskMs)
  // An absolute epoch stamp like `start=`, not a duration: the IDE takes the min across a multi-module
  // reload's lines and must never add it to the summing `IOS_STAGE_KEYS`.
  stages.firstTaskAtUnixMs?.let { append(" firsttask=").append(it) }
  stages.knMs?.let { append(" kn=").append(it) }
  stages.linkMs?.let { append(" link=").append(it) }
  stages.upstreamOtherMs?.let { append(" upstreamother=").append(it) }
  // A count, not a duration (see [IosLegStages.upstreamTasks]); safe because the IDE's `IOS_STAGE_KEYS`
  // is an allowlist that drops unknown keys.
  stages.upstreamTasks?.let { append(" upstreamtasks=").append(it) }
  // `upstreamstraddle` is a count and must never reach the IDE's summing allowlist; `preabsorbed` is a
  // duration that belongs there, since each leg of a multi-module reload absorbs its own.
  stages.upstreamStraddle?.let { append(" upstreamstraddle=").append(it) }
  stages.preAbsorbedMs?.let { append(" preabsorbed=").append(it) }
  // Counts (see [IosLegStages.knExecuted]), never in the summing allowlist; all three or none.
  stages.knExecuted?.let { append(" knexec=").append(it) }
  stages.knFromCache?.let { append(" kncache=").append(it) }
  stages.knUpToDate?.let { append(" knutd=").append(it) }
  // Emitted only when the overlay is off: the non-default arm is the one an A/B can silently fail to
  // reach, so a present key proves the knob turned, and the default line stays byte-for-byte unchanged
  // (`IosStageTimingTest` pins it). `0` rather than `false` so the IDE's long parser drops it cleanly;
  // it is a flag and must never join `IOS_STAGE_KEYS`.
  stages.sessionOverlay?.takeIf { !it }?.let { append(" sessionoverlay=0") }
  stages.deltaMs?.let { append(" delta=").append(it) }
  // Emitted only when the delta ran inside this action's wall: a present key means `task` already
  // contains `delta`. A flag, so never in the IDE's summing allowlist.
  stages.deltaInsideTask?.takeIf { it }?.let { append(" deltainline=1") }
  // A duration inside `delta`, safe for the IDE's summing allowlist, unlike `deltabytes`.
  stages.deltaKnMs?.let { append(" deltakn=").append(it) }
  // Bytes, not millis: separates "the delta tier built N bytes" from "it built nothing". Absent when
  // nothing was produced.
  stages.deltaBytes?.let { append(" deltabytes=").append(it) }
  stages.containerMs?.let { append(" container=").append(it) }
  stages.gateMs?.let { append(" gate=").append(it) }
  stages.pushMs?.let { append(" push=").append(it) }
  stages.settleMs?.let { append(" settle=").append(it) }
  stages.confirmMs?.let { append(" confirm=").append(it) }
  stages.copyMs?.let { append(" copy=").append(it) }
  stages.ackMs?.let { append(" ack=").append(it) }
  stages.deltaPushMs?.let { append(" deltapush=").append(it) }
  stages.deltaAckMs?.let { append(" deltaack=").append(it) }
}

/**
 * Reduces a task's [IosStageClock] to the record the line is built from. `gate` is a residual (the
 * fast-path bracket minus push, settle and confirm), as the Android line subtracts `confirmMs` from
 * `pushMs`. A fast path that returned before pushing reports the whole bracket as `gate`.
 */
internal fun IosStageClock.legStages(
  startedAtUnixMs: Long,
  taskNanos: Long,
  deltaBytes: Long? = null,
): IosLegStages {
  val fastPath = millis(IosStage.FASTPATH)
  val push = millis(IosStage.PUSH)
  val settle = millis(IosStage.SETTLE)
  // Inside the fast-path bracket like `push` and `settle`, so subtracted from `gate` too.
  val confirm = millis(IosStage.CONFIRM)
  return IosLegStages(
    startedAtUnixMs = startedAtUnixMs,
    taskMs = taskNanos / 1_000_000L,
    // The kill switch's witness, read here so this leg's own line shows what the leg did.
    sessionOverlay = iosSessionOverlayEnabled(),
    // Not subtracted from `task`: an upstream-built delta sits beside it, a lazily built one is already
    // inside it, and `deltainline=1` says which (see [IosLegStages.deltaInsideTask]).
    deltaMs = millis(IosStage.DELTA),
    deltaBytes = deltaBytes,
    containerMs = millis(IosStage.CONTAINER),
    // Subtracts what ran inside the bracket, not the keys' totals (see [IosStageClock.nestedMillis]).
    gateMs = fastPath?.let {
      (
        it - (nestedMillis(IosStage.FASTPATH, IosStage.PUSH) ?: 0L) -
          (nestedMillis(IosStage.FASTPATH, IosStage.SETTLE) ?: 0L) -
          (nestedMillis(IosStage.FASTPATH, IosStage.CONFIRM) ?: 0L)
        ).coerceAtLeast(0L)
    },
    pushMs = push,
    settleMs = settle,
    confirmMs = confirm,
    copyMs = millis(IosStage.COPY),
    ackMs = millis(IosStage.ACK),
    // Inside `task`, like everything in this action, and not subtracted from `gate`: the fast-path
    // bracket has closed by the time the delta tier is consulted.
    deltaPushMs = millis(IosStage.DELTAPUSH),
    deltaAckMs = millis(IosStage.DELTAACK),
  )
}

// The delta tier: route, ship, ack. A small relocated, signed reload delta replaces the warm restart
// for the edits it can carry, and must be invisible for every other edit: same tasks, timings and
// messages.

/**
 * What the declaration gate saw, as facts: the only input the delta tier may route on.
 *
 * Produced only by [iosDeltaCandidateFor], from [fastReloadGate]'s refusal (where the manifests are
 * present, parseable, unambiguous and not positively out of date), and carried in
 * [OpStreamPushResult.NotApplicable.deltaCandidate]. Every key is in the manifest's own
 * `"<fqName>(<paramTypeFqNames>)"` form, the same form `-PhotswanIosDeltaDecls` and
 * [HotSwanIosReloadDeltaTask.installDecls] take.
 *
 * "Not positively out of date" is weaker than "provably current": the gate tolerates
 * [ManifestProvenance.Unstamped]. That tolerance is unreachable here, since a manifest too old to carry
 * a `build` stamp comes from a producer that cannot emit `deltaInstallDecls`, and the device judges
 * provenance again (`hotSwanJudgeDelta`'s `ForeignBase`/`BaseIsNewer`/`ClosureMoved`). If a producer
 * ever ships a delta entry without a stamp, this must change.
 *
 * @property modified every declaration whose fingerprint moved and that exists on both sides: the
 *   gate's modified-and-offending keys plus [FastReloadGate.changedReloadable]. The gate runs before the
 *   socket attempt, so on a refused gate nothing was pushed for the socket-reloadable declarations
 *   either; leaving them out would let the coverage check pass while the delta carried none of them,
 *   and the reload would report "reloaded instantly (1 update(s))" over a stale screen. This is also
 *   the only shape a delta can carry: a compiled body over an existing `HotSwanBlocks.blockFor` site.
 * @property added declarations the running app was never built with. They have no site, so a delta
 *   body would install into the registry and render nowhere.
 * @property removed declarations the source no longer has; nothing a delta contains can take one back.
 * @property adapterEligible the adapter's ground truth: the composables it turned into `blockFor` sites
 *   (`op-stream-adapter-subjects.json`). A compiled body references nothing by id, so `installNative`
 *   has no admission check and cannot notice that nobody will ever read it.
 */
internal data class IosDeltaCandidate(
  val modified: List<String>,
  val added: List<String>,
  val removed: List<String>,
  val adapterEligible: Set<String>,
  /** [FastReloadGate.declaredTwice]: a delta installs by name too, so it cannot carry one copy either. */
  val declaredTwice: List<String> = emptyList(),
  /**
   * Declarations the device runs an earlier instant or delta install of, which this save neither
   * carries nor runs at its current fingerprint: a revert in the same save as an edit the gate refused.
   * A delta installs only what it carries, so nothing would take these back. Non-empty sends them back
   * first ([IosDeltaRoute.Ship.uninstallFirst]), or, with the uninstall off, refuses the delta
   * ([iosDeltaRouteFor]).
   */
  val staleInstalls: List<String> = emptyList(),
  /** The literal keys stamped in the files of [staleInstalls], dropped with their blocks ([iosLiteralKeysOfSources]). */
  val staleLiteralKeys: List<String> = emptyList(),
  /**
   * What the app process already runs at exactly this compile's source ([iosSessionLiveDecls]), which
   * is why `modified` may be wider than what the delta must carry. A subset of [modified] by
   * construction, and empty whenever the session record could not be proven.
   */
  val alreadyLive: Set<String> = emptySet(),
  /**
   * `declKey → fp` for every declaration the gate saw, so a ship records which source it installed, not
   * only which keys: "already live" is only ever true at a source.
   */
  val fingerprints: Map<String, String> = emptyMap(),
  /**
   * File-local promotion entries the baseline had and this compile does not: the discriminator between
   * a delta that lands and one that crashes the app. Empty also means unknown ([promotionLostSince]);
   * both read as nothing lost.
   */
  val promotionLost: Set<String> = emptySet(),
  /**
   * Declarations that call a composable excluded for `EARLY_RETURN_GROUP_EXIT`. Empty means no edge
   * known (an older sidecar schema, or a compile that predates `callers`), which routes as if there were
   * none.
   */
  val earlyReturnCallers: Set<String> = emptySet(),
  /**
   * The source file of every declaration the manifests this save read name, for
   * [iosCompiledSourceLines]: a delta carries every changed file's declarations, and the IDE must learn
   * which files' compiled bodies moved.
   */
  val sourceOf: Map<String, String> = emptyMap(),
  /** The `literal-keys/` directories beside those manifests, where each file's compiled text is hashed. */
  val literalKeyDirs: List<File> = emptyList(),
)

/**
 * The one construction of an [IosDeltaCandidate].
 *
 * [FastReloadGate] splits a changed declaration into two disjoint buckets: [FastReloadGate.offending]
 * (refused by the socket path) and [FastReloadGate.changedReloadable] (which it would have carried). A
 * declaration is `modified` because its fingerprint moved; which path would have carried it is
 * irrelevant, since the gate refused and nothing was carried. Adds and removes are subtracted from
 * `offending` because they have their own fields and their own refusal in [iosDeltaRouteFor].
 *
 * Keys the socket already installed are not subtracted, although a socket push does not promote the
 * baseline either, so "edit A, then edit B" refuses the delta for A. Subtracting them would be unsound:
 *  1. the record names keys, not the body behind them: after editing A again together with B, the
 *     delta would carry only B and the app would keep the first version of A under a green;
 *  2. the record over-records on purpose (cheap when it is used to refuse); reading it to subtract
 *     turns that fail-closed choice into a fail-open one;
 *  3. a `Silent` health verdict still records, on the strength of the `Ok` frame alone.
 * The over-refusal is fail-closed and named, and [iosDeltaRouteFor] does not claim the key was
 * one "your edit changed". The sound version, keyed by install-time fingerprints and a
 * device-attested install, is [IosDeltaCandidate.alreadyLive].
 */
internal fun iosDeltaCandidateFor(
  gate: FastReloadGate,
  adapterEligible: Set<String>,
  /**
   * `declKey → fp` for the same `current` set [gate] was computed from. Defaulted so the gate arithmetic
   * stays testable on its own.
   */
  fingerprints: Map<String, String> = emptyMap(),
  /** [iosSessionLiveDecls]'s answer, or empty when nothing about this process is proven. */
  alreadyLive: Set<String> = emptySet(),
  promotionLost: Set<String> = emptySet(),
  earlyReturnCallers: Set<String> = emptySet(),
): IosDeltaCandidate {
  val structural = gate.added.toSet() + gate.removed.toSet()
  val modified = LinkedHashSet<String>()
  gate.offending.filterNotTo(modified) { it in structural }
  // `offending` and `changedReloadable` are disjoint, so this union is exactly "the fingerprint moved
  // and the key is on both sides".
  modified += gate.changedReloadable
  return IosDeltaCandidate(
    modified = modified.toList(),
    added = gate.added,
    removed = gate.removed,
    adapterEligible = adapterEligible,
    declaredTwice = gate.declaredTwice,
    // Narrowed to `modified`, so a subtraction can only remove what the diff put there.
    alreadyLive = alreadyLive.filterTo(LinkedHashSet()) { it in modified },
    promotionLost = promotionLost,
    earlyReturnCallers = earlyReturnCallers,
    fingerprints = fingerprints,
  )
}

/** The delta tier's verdict for one reload: ship this image, or take the usual path for a named reason. */
internal sealed interface IosDeltaRoute {

  /**
   * Publish [delta] into the app's `Documents`.
   *
   * @property carried every declaration the image installs (its entry calls `installNative` once per
   *   entry): what the device's registry holds afterwards and what a later revert is held against.
   * @property changed the subset of [carried] this edit moved, reported as `N update(s)`: the gate's
   *   `modified` minus [IosDeltaCandidate.alreadyLive], since `carried` can be wider and a declaration
   *   the process has run since an earlier save is not an update. Never empty: [iosDeltaRouteFor]
   *   refuses rather than ship an image that changes nothing.
   */
  data class Ship(
    val carried: List<String>,
    val changed: List<String>,
    val delta: File,
    /**
     * An observation this reload shipped anyway, or `null`: currently a promotion loss that was not
     * refused because no early-return caller was involved. Reported rather than silently allowed, so a
     * crash without an early-return callee would arrive with its evidence.
     */
    val note: String? = null,
    /**
     * Declarations the app runs an earlier install of and this save reverted, which the device drops
     * before the image goes out ([iosSettleRevertByUninstall]). A delta installs only what it carries,
     * so without this a save that reverts one body and edits another would take the full reload.
     */
    val uninstallFirst: List<String> = emptyList(),
  ) : IosDeltaRoute

  /** Do nothing, and say [reason]: never a silent green, never a failed build. */
  data class Fallback(val reason: String) : IosDeltaRoute
}

/**
 * The routing decision, as one pure function. Every refusal is named and leaves the usual path
 * untouched: this decides before a byte reaches the device, and the caller either publishes the image
 * or logs the reason and falls through. Turning `-PhotswanIosDynamicCache=true` on can make a reload
 * faster, never make it fail.
 *
 * Checks run cheapest first, so the reason the user reads is the first thing that was wrong: is there a
 * tier, does it name anything, is there an edit to route, can the device host it, is the edit a shape a
 * delta can carry, does this delta carry it; only then [build] (the one expensive step, so saves the
 * socket carries or that are refused here never pay for `konanc`), and finally is the artefact real and
 * current. Freshness has two witnesses, since a previous delta can survive at the stable path: the file
 * [build] committed (not the path re-read), and [IosDeltaBuildOutcome.staleInput] (an input newer than
 * the delta), which still holds if the build ever moves out of this function.
 *
 * `carried` has one reader, [HotReloadIosTask.deltaInstallDecls], recovered from the compile's
 * `freeCompilerArgs` and handed to [build] and to the coverage checks as the same value; re-deriving it
 * from [candidate] would make the coverage check `modified ⊆ modified`. `IosDeltaShipDecisionTest`
 * guards that join. It is what the compiler was asked to carry, not what the image reports it installed
 * (see [IosDeltaStageRecord.installedDecls]).
 *
 * There is no "no declaration a delta could carry changed" refusal: a candidate exists only where the
 * gate refused, so an empty `modified` forces a non-empty `added ∪ removed`, which the shape check
 * names. A test pins that invariant.
 *
 * @param delta the well-known artefact path, or `null` when the tier is not wired (flag off, or the full
 *   leg); used only to answer "is there a tier".
 * @param carried the declarations the app module's compile was told to install
 *   ([IosDeltaEntry.declsFromCompilerArgs]), exactly what [build] compiles.
 * @param build the delta build, `null` when it produced nothing (its own `quiet` line says why).
 * @param containerPresent whether a `HotSwanReloadContainer` hosts the app; without one nothing loads a
 *   delta and the ack wait would be pure loss.
 * @param warmRestartedImage the Kotlin world in front of the app when a delta cannot reach it
 *   ([iosWarmRestartedImageOrNull]), or `null`.
 */
@Suppress("ReturnCount")
internal fun iosDeltaRouteFor(
  candidate: IosDeltaCandidate?,
  carried: List<String>,
  delta: File?,
  containerPresent: Boolean,
  warmRestartedImage: String?,
  build: (List<String>) -> IosDeltaBuildOutcome?,
  /**
   * The additions this build's delta carries: bare names, the set `deriveIosDeltaAbsentDecls` produced
   * and the compile received through `deltaAbsentDecls`. Empty means the carry is not active, and the
   * shape check then refuses every addition and removal.
   */
  carriedAbsent: Set<String> = emptySet(),
): IosDeltaRoute {
  if (delta == null) {
    return IosDeltaRoute.Fallback(
      "the reload-delta tier is not wired into this reload. $IOS_DYNAMIC_CACHE_SETUP_SENTENCE",
    )
  }
  if (carried.isEmpty()) {
    return IosDeltaRoute.Fallback(
      "the delta names no declarations — pass them with -P${InterpreterCompilerGradlePlugin.PROP_IOS_DELTA_DECLS}=<fqName>(<paramTypeFqNames>)[;…]",
    )
  }
  if (candidate == null) {
    return IosDeltaRoute.Fallback(
      "this reload did not stop at the declaration gate, so there is no named edit for a delta to carry",
    )
  }
  if (!containerPresent) {
    return IosDeltaRoute.Fallback(
      "no HotSwan reload container is hosting the app, so nothing on the device would ever load a delta",
    )
  }
  // Topology, a cost refusal as much as a correctness one. Once a delivered framework is embedded the
  // app renders a second, self-contained Kotlin world, and a delta binds into the shared dynamic-cache
  // one, so `HotSwanDeltaPoll` answers `delta-superseded` for the rest of the process. Shipping would add
  // a `deltaack` wait to every full reload until the app restarts.
  warmRestartedImage?.let {
    return IosDeltaRoute.Fallback(
      "the app has already warm-restarted onto a delivered framework ($it), which is a different Kotlin " +
        "world a delta cannot reach — restart the app to go back to the in-place reload path",
    )
  }
  // Shape. An add has no site to install over and a removal cannot be undone by an install; both need a
  // full reload, named. Only an install this delta does not carry is stale: a carried key is installed
  // again at this save's source, and a delta carries every adapted declaration of each changed file, so
  // an unchanged neighbour an earlier delta installed is carried again.
  val staleUncarried = candidate.staleInstalls.filterNot { it in carried }
  // With the uninstall on, the device drops the stale installs first; off, this refuses.
  if (staleUncarried.isNotEmpty() && !iosUninstallEnabled()) {
    return IosDeltaRoute.Fallback(
      "the app still runs an earlier reload of ${namedOrSummarised(staleUncarried)}, which this save " +
        "reverted, and a delta installs only what it carries, so it cannot take that back",
    )
  }
  if (candidate.declaredTwice.isNotEmpty()) {
    return IosDeltaRoute.Fallback(
      "another declaration in this package shares the name of ${namedOrSummarised(candidate.declaredTwice)}, and a " +
        "delta installs a body by name, so it cannot update just one of them",
    )
  }
  val structural = candidate.added + candidate.removed
  if (carriedAbsent.isEmpty()) {
    // The carry is not active for this reload: the plain shape gate.
    if (structural.isNotEmpty()) {
      return IosDeltaRoute.Fallback(
        "the edit adds or removes declarations (${namedOrSummarised(structural)}), which a " +
          "delta cannot carry — it installs a body over an existing site",
      )
    }
  } else {
    // Narrowed shape check, since "installs a body over an existing site" is not the whole truth here:
    //  - an addition the delta carries has its own definition inside the image
    //    (`<name>$hs$<hex>$hsCarried$<n>` for a function, an entry-local for a value), so it needs no
    //    site on the device. One it does not carry still needs a full reload, named.
    //  - a removal is answered by its callers: source that still called it would not compile, so every
    //    caller changed, every caller is in a changed file, and the carried set is derived per file, so
    //    the new bodies stop calling it. The old body stays installed and unreachable.
    val uncarried = candidate.added.filterNot { it.substringBefore('(').trim() in carriedAbsent }
    if (uncarried.isNotEmpty()) {
      return IosDeltaRoute.Fallback(
        "the edit adds ${namedOrSummarised(uncarried)}, which this delta does not carry — the running " +
          "app has no site for them and the image would not load",
      )
    }
  }
  // Renderability. `installNative` has no admission check (a compiled body references nothing by id), so
  // a body for a declaration the adapter never turned into a `blockFor` site installs and renders
  // nowhere. This has no socket-path analogue, and without it the result would be a silent green. It
  // covers only one of the compiler's refusal classes: `DeltaInstallEntryInjector` also drops keys for
  // reasons the Gradle side never sees (see [IosDeltaStageRecord.installedDecls]). Every offending key is
  // named, not just the first, so one build reports them all; the decision is all-or-nothing.
  //
  // Reachable only through the manual `-PhotswanIosDeltaDecls` hatch: automatic derivation
  // (`deriveIosDeltaDecls`) only ever picks from `subjectKeys`, so `carried ⊆ adapterEligible` holds by
  // construction on the IDE path. The hatch is exactly the population this guards, and the refusal
  // short-circuits ahead of the build.
  val unrenderable = carried.filter { it !in candidate.adapterEligible }
  if (unrenderable.isNotEmpty()) {
    return IosDeltaRoute.Fallback(
      "this delta carries ${unrenderable.size} declaration(s) with no reloadable site in this build, so a " +
        "body for them would install and never render: ${namedOrSummarised(unrenderable)}",
    )
  }
  // The crash cell: an edit that drops a `@Composable` lambda declaration, in a body that calls a
  // composable excluded for `EARLY_RETURN_GROUP_EXIT`, installs cleanly and passes every gate, then
  // crashes the app seconds later in the excluded callee's own lambda (invoked through
  // `AnimatedContent`). Both conditions are required: each half alone lands correctly, and refusing on
  // either would refuse working edits. Both inputs are empty when unknown (a compile that predates the
  // sidecars), and empty routes normally, never refuses.
  var promotionNote: String? = null
  if (candidate.promotionLost.isNotEmpty()) {
    val into = candidate.modified.filter { it in candidate.earlyReturnCallers }
    if (into.isEmpty()) {
      // Broad-only: shipped, and reported. See [IosDeltaRoute.Ship.note].
      promotionNote =
        "this edit removed ${namedOrSummarised(candidate.promotionLost)} — a composable lambda the " +
        "running image still holds — but no changed declaration calls a composable this build could " +
        "not adapt, so the delta was shipped. If this reload misbehaves, this line is the one to quote"
    }
    if (into.isNotEmpty()) {
      return IosDeltaRoute.Fallback(
        "this edit removed ${namedOrSummarised(candidate.promotionLost)} — a composable lambda the " +
          "running image still holds — from ${namedOrSummarised(into)}, which calls a composable this " +
          "build could not adapt (an early return puts a second group cleanup inside its region). A " +
          "delta for that pair installs, passes every gate and then crashes the app, so this reload " +
          "takes the full leg instead",
      )
    }
  }

  // Coverage, the check the tier's honesty rests on. The delta is compiled from a fixed set of
  // declarations, so anything this save moved outside that set keeps its old body on the device;
  // shipping anyway would return before [fastFallbackReport], so the IDE's full reload would never fire
  // either.
  //
  // `candidate.modified` includes the socket-reloadable keys ([FastReloadGate.changedReloadable]); they
  // are not already handled, because the gate runs before the socket attempt and a refused gate pushed
  // nothing.
  //
  // The sentence must not say "your edit changed it": `modified` is the diff against the last full
  // delivery's baseline, which only a full reload promotes, so a key the socket applied two saves ago is
  // still `modified`. Every uncarried key is named.
  //
  // [IosDeltaCandidate.alreadyLive] is subtracted: a declaration whose current source this process
  // already runs needs no new body. It is empty unless the same app launch, the same Kotlin image, no
  // device revert since, and the same fingerprint per key are all proven ([iosSessionLiveDecls]), so
  // unknowns leave this filter as the identity.
  val uncarried = candidate.modified.filter { it !in carried && it !in candidate.alreadyLive }
  if (uncarried.isNotEmpty()) {
    // When every one of them is a declaration a delta could never carry (a top-level property,
    // typealias or class has no `HotSwanBlocks.blockFor` site), say that instead of the baseline hedge
    // below, which would send the developer to the wrong place. As in [fastGateRefusalReason], a
    // specific reason only when it accounts for the whole set; any mix keeps the general sentence.
    if (uncarried.none { isFunctionDeclKey(it) }) {
      val hasOne = if (uncarried.size == 1) "is not a declaration that has one" else "are not declarations that have one"
      return IosDeltaRoute.Fallback(
        "a delta installs a compiled body over an existing reload site, and ${namedOrSummarised(uncarried)} " +
          "$hasOne — a top-level property, typealias or class can never ride a delta, whatever it carries; " +
          "the full reload will apply it",
      )
    }
    return IosDeltaRoute.Fallback(
      "this delta does not carry ${uncarried.size} declaration(s) that differ from what the app was last " +
        "FULLY reloaded with — not necessarily an edit from this save, because only a full reload advances " +
        "that baseline: ${namedOrSummarised(uncarried)}",
    )
  }
  // An image that would change nothing is a refusal: it would print `reloaded … instantly (0 update(s))`
  // after spending `konanc` on bodies the device already runs. Reachable only on a save that moved a
  // file without moving any fingerprint (a comment, a reformat) while the rest of the changed set is
  // live.
  val changed = candidate.modified.filterNot { it in candidate.alreadyLive }
  if (changed.isEmpty()) {
    return IosDeltaRoute.Fallback(
      "this delta would change nothing — the app is already running the current source of every " +
        "declaration it carries",
    )
  }
  // The only line that costs `konanc` time; every refusal above is free. Nothing above needs an image:
  // `carried` is the set the compile was told to carry, so the most common refusals are decided from the
  // compile's own arguments.
  val produced = build(carried)
    ?: return IosDeltaRoute.Fallback("no delta was built for this reload (see its own line above)")
  // Freshness, witness 1: `produced` exists only because the call above committed an image through
  // `.staging/` in this reload, and [IosDeltaBuildOutcome.delta] is that committed file, so a `Ship` can
  // only name a file this call wrote.
  produced.absence?.let { return IosDeltaRoute.Fallback(it) }
  // Freshness, witness 2: the artefact's ordering against the klib it was compiled from, or the reason
  // that could not be checked; either way the delta is not shown to be current. Kept because it
  // survives a refactor that moves the build out of this call.
  produced.staleInput?.let {
    return IosDeltaRoute.Fallback("the delta cannot be shown to be current: $it")
  }
  return IosDeltaRoute.Ship(
    carried = carried,
    changed = changed,
    delta = produced.delta,
    note = promotionNote,
    uninstallFirst = staleUncarried,
  )
}

/**
 * The delta build, invoked at most once per reload task action and only if the routing asks for it.
 *
 *  - At most once: `deliverLegs` routes each selected simulator independently, and one image serves
 *    all of them.
 *  - It remembers what it spent, produced or refused, so [HotReloadIosTask.deliver]'s stage line can
 *    print `delta=`. [record] stays `null` when the build was never asked for, so an absent `delta=`
 *    says the save paid nothing.
 */
internal class IosLazyDeltaBuild(private val build: (List<String>, Long) -> IosDeltaBuildOutcome?) {

  /** What the one build spent and produced, or `null` when the routing never asked for one. */
  var record: IosDeltaStageRecord? = null
    private set

  private var outcome: IosDeltaBuildOutcome? = null
  private var invoked = false

  /**
   * Builds the delta for [decls], or returns the memoised result. `null` means nothing was produced;
   * the build's own `quiet` line says why.
   */
  fun of(decls: List<String>, appLaunchStamp: Long = 0L): IosDeltaBuildOutcome? {
    if (invoked) return outcome
    invoked = true
    val startedNanos = System.nanoTime()
    var producedBytes: Long? = null
    var konanMillis: Long? = null
    try {
      outcome = build(decls, appLaunchStamp)?.also {
        producedBytes = it.producedBytes
        konanMillis = it.konanMillis
      }
    } finally {
      record = IosDeltaStageRecord(
        millis = (System.nanoTime() - startedNanos) / 1_000_000L,
        producedBytes = producedBytes,
        installedDecls = if (producedBytes == null) emptyList() else decls,
        konanMillis = konanMillis,
      )
    }
    return outcome
  }
}

/**
 * What a lazily invoked delta build left behind. `null` from the builder means it produced nothing, and
 * the well-known path is then guaranteed empty ([buildIosReloadDelta]'s `.staging/` commit point).
 *
 * @property delta the file the build committed, not the path it was asked to write; [IosDeltaRoute.Ship]
 *   carries this one, so only an image produced by the invoking reload can be published.
 * @property producedBytes its size, for the stage line and the success note.
 * @property absence [iosReloadDeltaAbsence] of [delta], passed in so the routing stays pure.
 * @property staleInput why [delta] cannot be shown to be current ([iosDeltaStaleInputOrNull]), or
 *   `null`. Any non-null value refuses, including the one the caller synthesises when the inputs could
 *   not be listed: this witness fails closed.
 */
internal data class IosDeltaBuildOutcome(
  val delta: File,
  val producedBytes: Long,
  val absence: String?,
  val staleInput: String?,
  /** The `konanc` wall inside this build, or `null` if the driver did not report one. */
  val konanMillis: Long? = null,
)

/**
 * The delta's own ordering evidence: why [delta] cannot be shown to be current, or `null` when nothing
 * casts doubt on it (including when [delta] cannot be read, which the absence check refuses on its own).
 *
 * Strict `>` at whole-second granularity: `konanc` rewrites the klib's `ir/files.knf` while it caches
 * the entry out of it, so after a successful build the klib is milliseconds newer than the delta, and a
 * millisecond comparison would refuse every reload. The staleness this asks about is a later build
 * rebuilding the klib, seconds to minutes away. The device's `hotSwanJudgeDelta` compares fractional
 * seconds, so the host is deliberately coarser: anything let through here is judged again on the device
 * (`delta-stale`), which is the safe direction.
 *
 * Directories are walked rather than stat'ed: a directory's mtime does not move when a file inside it
 * is rewritten in place. The walk must be total: on an unreadable directory `File.listFiles()` returns
 * `null` without throwing, and `walkTopDown()`'s default treats that as empty, which would hide every
 * newer file under it. `onFail { _, e -> throw e }` turns that into a refusal: not knowing whether the
 * delta is current is not the same as knowing that it is. The call site guards the collection
 * resolution itself the same way.
 */
internal fun iosDeltaStaleInputOrNull(delta: File, inputs: Iterable<File>): String? {
  val deltaAtSeconds = delta.takeIf { it.isFile }?.lastModified()?.takeIf { it > 0L }?.div(1000L)
    ?: return null
  for (root in inputs) {
    val newer = runCatching {
      root.walkTopDown()
        // Without this the walk reports a directory it cannot list as empty: fail-open in the one
        // witness that exists to fail closed.
        .onFail { _, failure -> throw failure }
        .firstOrNull { it.isFile && it.lastModified() / 1000L > deltaAtSeconds }
    }.getOrElse { failure ->
      return "${root.name} could not be read (${failure.javaClass.simpleName}), " +
        "so nothing here can say whether ${delta.name} predates it"
    } ?: continue
    return "${newer.name} was written after ${delta.name}"
  }
  return null
}

/**
 * The file name suffix the device's discovery scans for (`HotSwanNativeDelta.DELTA_SUFFIX`), which
 * tells the container's delta pass from its framework pass. A frozen wire contract, duplicated because
 * `hotswan-ios` is a separate Gradle build, and pinned by test.
 */
internal const val IOS_DELTA_FILE_SUFFIX: String = ".hotswandelta"

/**
 * Suffix of a delivery's provenance sidecar (`<name>.framework.hotswan-base`), as the runtime spells it
 * (`HotSwanDeliveryProvenance.HOTSWAN_DELIVERY_BASE_SUFFIX`). A frozen contract duplicated like
 * [IOS_DELTA_FILE_SUFFIX] and pinned by test; read here only so a sidecar never outlives its payload.
 */
internal const val IOS_DELIVERY_BASE_SIDECAR_SUFFIX: String = ".hotswan-base"

/**
 * Whether [name] is a delivered reload framework, the only thing [reclaimPriorIosDeliveries] may delete.
 *
 * Mirrors the runtime's `hotSwanIsReclaimableDelivery`, and kept as a separate pure predicate because
 * the caller deletes recursively inside the app's `Documents/`, which also holds `hotswan_state.bin`,
 * the port file, the container presence marker and the delivery verdict. `.stg_*` is excluded: here it
 * may belong to a concurrent host (a second Gradle invocation delivering into the same simulator), and
 * our own staging directory is removed by name.
 */
internal fun iosIsReclaimableDelivery(name: String): Boolean =
  name.endsWith(".framework") && !name.startsWith(".stg_") && name != ".framework"

/** The prior deliveries in [names] that this delivery supersedes: everything reclaimable except [keep]. */
internal fun iosSupersededDeliveries(names: List<String>, keep: Set<String>): List<String> =
  names.filter { iosIsReclaimableDelivery(it) && it !in keep }.sorted()

/**
 * The host's half of bounding `Documents/`: one delivery on disk, not one per reload.
 *
 * Each full reload copies a framework into the app's `Documents/` under a unique base name
 * (`hotswanreload<base36-millis><n>`), so the copy's initial `destination.deleteRecursively()` can
 * never remove an earlier delivery. A hosting `HotSwanReloadContainer` reclaims payloads on every poll,
 * but the container is a manual Swift line while `HotSwanReloadableRoot` is auto-injected, so a
 * plugin-only consumer has nothing that reclaims them except the cold-launch purge. So the host cleans
 * up before it copies, as the delta leg does for `*.hotswandelta` ([shipIosReloadDelta], property 4).
 *
 * Removing them is safe, even for the bundle whose image is live:
 *  1. the runtime does the same right after `dlopen`: a delivery bundle carries no resources, only the
 *     Mach-O is read, via `dlopen(path)` rather than `NSBundle`, and on POSIX unlinking a mapped file
 *     keeps the mapping and its unfaulted pages valid;
 *  2. everything removed is superseded by the payload being published now; losing a race with a poll
 *     mid-`dlopen` costs only that prior delivery (an open descriptor keeps its bytes, an unlink before
 *     the open makes `dlopen` fail cleanly);
 *  3. collision detection is untouched: the container's `loaded` map lives in memory.
 *
 * The provenance sidecar goes with its payload, second, so a partial failure never leaves a sidecar
 * describing a bundle that is gone. Best-effort and total: a failed delete never fails a reload.
 * Returns how many payloads are no longer on disk.
 */
internal fun reclaimPriorIosDeliveries(documents: File, keep: Set<String>): Int {
  val names = runCatching { documents.list()?.toList() }.getOrNull().orEmpty()
  var reclaimed = 0
  for (name in iosSupersededDeliveries(names, keep)) {
    val payload = File(documents, name)
    val removed = runCatching { !payload.exists() || payload.deleteRecursively() }.getOrDefault(false)
    if (!removed) continue
    reclaimed++
    runCatching { File(documents, name + IOS_DELIVERY_BASE_SIDECAR_SUFFIX).delete() }
  }
  return reclaimed
}

/**
 * `hotswan_v2_container.delta.ack`, where the container writes what became of a delta. A different
 * file from [HOTSWAN_CONTAINER_ACK_NAME] because the delta token space is disjoint from the framework
 * one: a delta verdict in the framework's ack would turn a `consumed` delivery into an unknown token.
 * Mirrors `hotSwanDeltaAckPath()`.
 */
internal const val HOTSWAN_DELTA_ACK_NAME: String = "$HOTSWAN_CONTAINER_MARKER_NAME.delta.ack"

/**
 * How long the delta tier waits for the container's verdict.
 *
 * Much shorter than [IOS_DELIVERY_ACK_TIMEOUT_MS]: the framework leg has already paid the relink and
 * the copy when it waits, while this wait sits in front of a fallback, so every millisecond spent on a
 * delta that will not be acked is added to the full reload that follows.
 *
 * It must cover two device ticks: one discovers and loads the image, the next settles the verdict,
 * since an adopted delta's ack is withheld until the composition has run the installed body. A refusal
 * is acked on the first tick.
 *
 * The value over-provisions on purpose. A timeout too long only delays a fallback that would run
 * anyway; one too short abandons a delta the device did adopt and forces a full reload for nothing.
 * Tighten it only with a measured distribution.
 */
internal const val IOS_DELTA_ACK_TIMEOUT_MS: Long = 4_000

/**
 * `delta-pending`: the container has taken a delta and owes exactly one more tick.
 *
 * A frozen wire contract mirrored from `hotswan-ios`'s `HOTSWAN_DELTA_PENDING_TOKEN` (duplicated and
 * pinned by test), and deliberately not a member of [IosDeltaVerdict]: it is not an answer about the
 * delta, so [iosDeltaRefusalReason]'s total `when` cannot reach it, and [parseDeltaAck] maps it to
 * `null` (not proven), like any unknown token.
 */
internal const val IOS_DELTA_PENDING_TOKEN: String = "delta-pending"

/**
 * Whether [raw] is the container's "taken, verdict withheld" notice. Read like [parseDeltaAck] reads a
 * verdict (first non-blank line, first token), so the two cannot disagree; it answers only "is the
 * device still working on it", never "what did it decide".
 */
internal fun iosIsDeltaPendingNotice(raw: String?): Boolean {
  val line = raw?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim() ?: return false
  return line.split(Regex("\\s+")).firstOrNull() == IOS_DELTA_PENDING_TOKEN
}

/**
 * How much longer the host waits once the container has said it took the delta.
 *
 * [IOS_DELTA_ACK_TIMEOUT_MS] is spent blind: on a delta that will never be acked (app not running,
 * paused in a debugger, runtime too old), every millisecond is added to the full reload. This grace is
 * spent only after the device said it has the delta and owes one tick, where giving up early is the
 * costlier mistake: the alternative is a full relink plus a warm restart that latches
 * `delta-superseded` for the rest of the process. Sized for a run loop under launch-time load; the total
 * wait is bounded at `IOS_DELTA_ACK_TIMEOUT_MS + this` and reachable only via the notice.
 */
internal const val IOS_DELTA_PENDING_GRACE_MS: Long = 4_000

/**
 * The verdicts a container may write for one delta: a frozen wire contract mirrored from
 * `hotswan-ios`'s `HotSwanDeltaVerdict` (duplicated and pinned by test). Only [INSTALLED] means a
 * compiled body reached the live registry. An unknown token maps to nothing, so a newer container's new
 * verdict reads as not proven, never as success.
 */
internal enum class IosDeltaVerdict(val token: String) {
  INSTALLED("delta-installed"),
  OFF("delta-off"),
  STALE("delta-stale"),
  UNRELOCATED("delta-unrelocated"),
  MALFORMED("delta-malformed"),
  ENTRY_MISSING("delta-entry-missing"),
  ENTRY_THREW("delta-entry-threw"),
  ZERO_INSTALL("delta-zero-install"),
  REVERTED("delta-reverted"),
  SUPERSEDED("delta-superseded"),
  DUPLICATE("delta-duplicate"),
  ;

  internal companion object {
    /** The verdict [token] names, or null when this host does not know it. */
    fun ofToken(token: String): IosDeltaVerdict? = entries.firstOrNull { it.token == token }
  }
}

/**
 * One parsed delta verdict: `<verdict> <imageToken> <epochMillis>`, the same three-token encoding as
 * [IosDeliveryAck] over a different vocabulary. [imageId] and [atUnixMs] are diagnostic.
 */
internal data class IosDeltaAck(
  val verdict: IosDeltaVerdict,
  val imageId: String? = null,
  val atUnixMs: Long? = null,
)

/**
 * What one delta push learned: the verdict, when the container reached one inside the budget, and
 * whether it ever said it had taken the delta. [taken] only changes the refusal sentence: once a
 * container announced `delta-pending`, "the app never reported what it did with it" would be false. No
 * verdict is still no proof, so the route is unchanged.
 */
internal data class IosDeltaPush(
  val ack: IosDeltaAck?,
  val taken: Boolean = false,
)

/**
 * Parses the container's single-line delta verdict, or null when [raw] is absent, blank, or does not
 * start with a token this host knows. Null means unknown and is never success.
 */
internal fun parseDeltaAck(raw: String?): IosDeltaAck? {
  val line = raw?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim() ?: return null
  val tokens = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
  val verdict = tokens.firstOrNull()?.let { IosDeltaVerdict.ofToken(it) } ?: return null
  return IosDeltaAck(
    verdict = verdict,
    imageId = tokens.getOrNull(1)?.takeIf { it.isNotBlank() },
    atUnixMs = tokens.getOrNull(2)?.toLongOrNull(),
  )
}

/**
 * What the host says about a delta verdict: `null` when it applied, a user-facing sentence when it did
 * not. Total over the enum (no `else`), so a new verdict fails to compile here rather than falling into
 * a neighbour.
 */
internal fun iosDeltaRefusalReason(verdict: IosDeltaVerdict): String? = when (verdict) {
  IosDeltaVerdict.INSTALLED -> null
  // The remedy names the switch the user has (the IDE launches the simulator app), and keeps the
  // environment variable for CLI and Xcode users, who have no switch.
  IosDeltaVerdict.OFF ->
    "the app's native-block path is OFF, so it refused the delta — turn on Settings > Tools > Compose HotSwan > " +
      "\"iOS reload delta\" (HotSwan relaunches the simulator app with it), or launch the app yourself " +
      "with HOTSWAN_NATIVE_BLOCKS=1 in its environment"
  IosDeltaVerdict.STALE -> "the app judged the delta stale (it was compiled against a different build)"
  IosDeltaVerdict.UNRELOCATED ->
    "the app refused the delta as unrelocated — it was not built against the dynamic-cache closure this " +
      "app is running, so loading it would have brought a second copy of the Kotlin world"
  IosDeltaVerdict.MALFORMED -> "the app could not read the delta as a Mach-O image"
  IosDeltaVerdict.ENTRY_MISSING -> "the delta carried no install entry the app could resolve"
  IosDeltaVerdict.ENTRY_THREW -> "the delta's install entry threw on device"
  IosDeltaVerdict.ZERO_INSTALL -> "the delta ran and installed nothing — every body in it was refused"
  // `HotSwanDeltaPoll` withholds an adopted delta's verdict until its next settle pass, then writes
  // exactly one statement: `delta-installed` if the block survived the composition running it,
  // `delta-reverted` if the post-settle slot gate or the per-key runtime containment took it back. This
  // host's existing wait outlives that settle. Still not a render confirm.
  IosDeltaVerdict.REVERTED ->
    "the delta installed and the app's post-settle gate took it back, so the edit is not on screen"
  IosDeltaVerdict.SUPERSEDED ->
    "the app has already warm-restarted onto a delivered framework, which a delta cannot reach"
  IosDeltaVerdict.DUPLICATE -> "the app had already judged an image at this path"
}

/**
 * What the host says when the budget ran out with no verdict.
 *
 * `false`: nothing on the device said anything, and the reasons are all "the app is not there to
 * answer" (not running, paused in a debugger, a runtime too old for the delta vocabulary). `true`: the
 * container announced it took the delta (`delta-pending`) and was still judging when the budget,
 * including [IOS_DELTA_PENDING_GRACE_MS], ran out; the other sentence would be false then. Both refuse:
 * a notice is not a verdict, so the reload takes the full leg either way.
 */
internal fun iosDeltaNoVerdictReason(taken: Boolean): String = if (taken) {
  "the app took the delta and was still judging it when the " +
    "${IOS_DELTA_ACK_TIMEOUT_MS + IOS_DELTA_PENDING_GRACE_MS}ms budget ran out, so this reload could not " +
    "be told whether the edit landed"
} else {
  "the app never reported what it did with it (waited ${IOS_DELTA_ACK_TIMEOUT_MS}ms)"
}

/**
 * `-PhotswanIosChangedSources`: the absolute paths (comma or path-separator separated) the IDE considers
 * changed for this reload. Optional; absent leaves [HotReloadIosTask.changedSourcePaths] empty.
 */
internal const val IOS_CHANGED_SOURCES_PROPERTY: String = "hotswanIosChangedSources"

/**
 * The phrase the device puts in a latched gate-revert reason: the substring that tells a `Failed`
 * caused by an accepted-then-reverted previous push from a rejection of this push.
 *
 * `hotswan-ios`'s `HotSwanBlocks.finishReloadGate` builds "HotSwan: the reload of the composable with
 * funKey=<k> was applied and then REVERTED on device …", `IosReloadHealthRecorder.recordRevert` latches
 * it, `OpStreamReloadHandler.handle` replays it as `RestartRequired(reason)` on the next reload, and
 * `sendOpStreamReload` wraps it as `Failed("restart required: $reason")`, so the phrase survives into
 * [push.reason]. Matched as prose because `RestartRequired` has other causes and nothing else on the
 * wire distinguishes them. A miss keeps the `instant reload rejected` head, and the full reload runs
 * either way.
 */
internal const val IOS_DEVICE_REVERT_MARKER: String = "was applied and then"

/**
 * Whether this `Failed` reason is a latched gate revert, describing a previous push the device applied
 * and then discarded, rather than a rejection of this push. Only the log head depends on it; both take
 * the full reload, so a false negative costs only the less precise wording. See
 * [IOS_DEVICE_REVERT_MARKER].
 */
internal fun isLatchedDeviceRevert(reason: String): Boolean = reason.contains(IOS_DEVICE_REVERT_MARKER)

/**
 * The cross-module dependency-manifest set together with the resolution failures that shrank it; the
 * result of [HotReloadIosTask.dependencyManifestResolution].
 *
 * [files] is the sorted, de-duplicated list of existing dependency manifests, own manifest excluded.
 * [failures] holds one line per resolution that threw; it is empty on every ordinary build. Non-empty
 * means the module set is incomplete in an unknown way, so the socket fast path must be refused.
 */
internal data class IosDependencyManifests(val files: List<File>, val failures: List<String>) {

  /**
   * The push verdict this resolution forces, or `null` when it forces none. Any failure yields an
   * [OpStreamPushResult.NotApplicable], which [fastPathDecision] routes to [FastDecision.COPY] on the
   * full task (the warm restart relinks every module) and to [FastDecision.FALLBACK] on the link-free
   * task. Never [OpStreamPushResult.Failed]: nothing was pushed and no device refused anything.
   */
  fun refusalOrNull(): OpStreamPushResult.NotApplicable? = failures
    .takeIf { it.isNotEmpty() }
    ?.let { OpStreamPushResult.NotApplicable(dependencyManifestRefusalReason(it)) }
}

/**
 * The `quiet` note for one dependency-manifest resolution failure. It names the consequence (an edit to
 * the module would look applied and stay stale), not just the mechanism. Emitted under
 * [IOS_DIAGNOSTIC_NOTE_HEAD]: the reload still succeeds via the full reload.
 */
internal fun dependencyManifestDropNote(detail: String): String =
  "could not resolve the dependency modules' instant-reload data ($detail). A module missing here is in " +
    "neither the instant-reload gate's current set nor its baseline, so an edit to it would pass the gate " +
    "with nothing pushed for it and stay stale on screen — instant reload is refused for this build and " +
    "the full reload applies every module instead."

/**
 * The `NotApplicable` reason for a dependency-manifest resolution failure: the short form inside
 * `hotswan-ios: instant reload not applicable (…)`. The details are already on the note channel
 * ([dependencyManifestDropNote]).
 */
internal fun dependencyManifestRefusalReason(failures: List<String>): String =
  "could not resolve the dependency modules' instant-reload data: ${failures.take(3)}"

/**
 * The refusal message for a framework delivery that nothing will consume: the payload is in the app's
 * `Documents`, but no reload container hosts the app, so nothing will `dlopen` it and the edit stays
 * stale. It names the mechanism, the remedy and what still works, so the user needs no internal knob.
 *
 * It also states the promote-with-retry consequence (see [BASELINE_UNCONSUMED_SUFFIX]): the gate
 * baseline is advanced (instant reload keeps working), but the delivery is recorded as unconsumed, so
 * every following full reload re-delivers the framework, even when nothing changed
 * ([IOS_UNCONSUMED_RETRY_REASON]), until a container consumes one. The retry sentence must stay in
 * lockstep with that behaviour.
 *
 * The compiler plugin wraps the iOS entry in `hotSwanHostInReloadContainer(...)` (`hotswan-ios`'s
 * `HotSwanAutoContainer.kt`), so applying the plugin is enough. That needs an entry it can re-invoke
 * inside the reloaded image: a top-level zero-argument factory returning a `UIViewController`, in a
 * module the plugin is applied to. A missing container marker means one of those did not hold, so the
 * message names that first; the manual Swift root is the fallback for an entry the pass cannot reach.
 *
 * The zero-argument requirement is a real limit. A delivered framework is a second Kotlin/Native image
 * with its own runtime: a Kotlin class-typed argument handed across is accepted but reads wrong field
 * values (silently wrong data, not a crash), while interface-typed arguments, Swift/ObjC objects and
 * Foundation types cross correctly. The followable remedy is a zero-argument wrapper that resolves the
 * Kotlin-typed dependencies inside Kotlin (a DI graph lookup, an object holder).
 */
internal fun unconsumedDeliveryReport(base: String, bundleId: String, udid: String): String =
  // The head is `delivery NOT consumed`, never `delivered`: the IDE treats
  // `output.contains("hotswan-ios: delivered")` as success, so a head starting that way would count the
  // report that says the edit is stale as a delivery. The distinct head lets the IDE stream it and turn
  // the outcome red (`parseReloadResult`), and keeps `resolveIosGradleFailureReason`'s exclusions
  // unambiguous. Pinned by test. The UDID is included because a multi-simulator delivery prints one
  // report per container-less simulator.
  "hotswan-ios: delivery NOT consumed — $base.framework was delivered to simulator $udid " +
    "but NOTHING WILL LOAD IT there, so the edit stays stale on that simulator. " +
    "No HotSwan reload container is hosting '$bundleId' (no Documents/$HOTSWAN_CONTAINER_MARKER_NAME), " +
    "and only the container can load a delivered framework. The compiler plugin auto-injects BOTH the " +
    "reload ROOT (state + instant reload) AND the container — no Swift line is needed — but it can only " +
    "do so around a Compose ENTRY it is able to re-invoke inside the reloaded image, so what is missing " +
    "here is the ENTRY SHAPE: a top-level ZERO-ARGUMENT factory returning a UIViewController, in a " +
    "module the HotSwan plugin is applied to (e.g. `fun MainViewController(): UIViewController = " +
    "ComposeUIViewController { App() }`). Check those two things first — the plugin applied to the " +
    "module that owns your iOS entry, and that entry taking no parameters. " +
    "IF YOUR COMPOSE ENTRY TAKES ARGUMENTS from Swift (e.g. " +
    "`fun MyScreenViewController(viewModel: MyViewModel, factory: SomeNativeFactory)`), that zero-argument " +
    "requirement is a hard limit, not a style choice: a delivered framework is a SECOND Kotlin/Native " +
    "image, and a Kotlin CLASS-typed argument cannot be handed to it — the second image accepts " +
    "the object and then reads silently WRONG field values, so HotSwan refuses instead of corrupting your " +
    "UI. (Kotlin INTERFACE-typed arguments and Swift/ObjC-supplied objects do cross correctly.) The " +
    "followable remedy is a zero-argument wrapper that resolves those Kotlin-typed dependencies inside " +
    "Kotlin — from your DI graph or an object holder — and hosts THAT. For an entry the auto-injection " +
    "cannot reach at all, the manual Swift root stays available and takes the same zero-argument entry: " +
    "`HotSwanReloadContainerKt.hotSwanReloadContainerViewController(entryFacade: \"<YourEntryFileKt>\")`. " +
    "Until then only instant reload can apply edits, so an edit instant reload does not support " +
    "cannot be hot-reloaded in this app. This delivery is recorded as unconsumed and the framework " +
    "will be re-delivered on every following full reload until a reload container consumes one — but " +
    "nothing can load it before the container exists, so rebuild and reinstall the app to see this " +
    "edit now."

//
// The full leg proves delivery rather than inferring it. Consumption is asynchronous (the container's
// Documents poll `dlopen`s the payload later), and the presence marker only says a container exists.
// The container therefore writes a single-line verdict file next to the marker (its name plus
// [CONTAINER_DELIVERY_ACK_SUFFIX]): one [IosDeliveryVerdict] token, then the image identity token and
// an epoch-millis timestamp. Only `consumed` may print the success head and clear the delivery-retry
// record.
//

/**
 * Suffix appended to [HOTSWAN_CONTAINER_MARKER_NAME] to name the container's per-delivery verdict file,
 * so the contract is "the marker, plus `.ack`".
 *
 * The two files do not share a lifetime. The cold-launch reset purges the marker by exact path
 * (`hotSwanColdLaunchReset`) and leaves siblings, so the `.ack` survives a cold launch; on the device
 * only a booting container clears it (`writeContainerMarker` → `hotSwanClearDeliveryVerdict`),
 * deliberately, since the root's reset runs after the entry and would otherwise erase an entry
 * decline's `no-container`. The host deletes it before every delivery ([awaitDeliveryAck]'s
 * `staleText`). So a `.ack` on disk is evidence that a container acks ([iosDeliveryAckExpected]), never
 * evidence of what happened to this delivery.
 */
internal const val CONTAINER_DELIVERY_ACK_SUFFIX: String = ".ack"

/** `hotswan_v2_container.ack`: the file [HOTSWAN_CONTAINER_MARKER_NAME]'s writer acks each delivery in. */
internal const val HOTSWAN_CONTAINER_ACK_NAME: String =
  "$HOTSWAN_CONTAINER_MARKER_NAME$CONTAINER_DELIVERY_ACK_SUFFIX"

/**
 * How long the full leg waits for the container's delivery verdict before reporting that it could not
 * be proven. The container polls `Documents`, then `dlopen`s a whole Kotlin/Native framework, resolves
 * the entry and embeds a view controller, so the floor is a few seconds; this is several times that.
 * The wait is entered only when a container is present and the runtime writes acks
 * ([iosRuntimeReportsDeliveryAck]).
 */
internal const val IOS_DELIVERY_ACK_TIMEOUT_MS: Long = 12_000

/** How often [awaitDeliveryAck] re-reads the verdict file while waiting. */
internal const val IOS_DELIVERY_ACK_POLL_MS: Long = 100

/**
 * The verdicts a reload container may write for one delivery: a frozen wire contract, mirrored by the
 * container in `hotswan-ios`. The token is the verdict file's first whitespace-separated word.
 *
 * Only [CONSUMED] means the delivered framework reached the screen. Every other token is a named
 * device-side failure:
 *  - [NO_CONTAINER]: nothing hosts the app, so nothing will `dlopen` the payload;
 *  - [ENTRY_MISSING]: the image loaded but exposes no re-invocable Compose entry;
 *  - [ENTRY_THREW]: the entry threw while being constructed; the image was abandoned;
 *  - [EMBED_FAILED]: the entry resolved but its view controller could not be embedded;
 *  - [STALE_DELIVERY]: the payload failed its provenance check and was never `dlopen`ed;
 *  - [NAME_COLLISION]: this app process already adjudicated the base name, so the payload was dropped.
 *
 * An unknown token maps to nothing and reads as "not proven", never success ([parseDeliveryAck]). It
 * is not free, though: [awaitDeliveryAck] treats it as a torn read and re-polls to the deadline, then
 * claims the container never reported. Keep this enum in lockstep with `hotswan-ios`'s
 * `HotSwanDeliveryVerdict` (a separate Gradle build; the tokens are duplicated and pinned by test).
 */
internal enum class IosDeliveryVerdict(val token: String) {
  CONSUMED("consumed"),
  NO_CONTAINER("no-container"),
  ENTRY_MISSING("entry-missing"),
  ENTRY_THREW("entry-threw"),
  EMBED_FAILED("embed-failed"),
  STALE_DELIVERY("stale-delivery"),

  /**
   * A framework of this exact base name was already adjudicated by this app process, so the new one
   * was dropped unopened. iOS `dlclose` is a no-op and Kotlin/Native bakes the ObjC class-name prefix
   * from the base name, so a second image under a bound name resolves the stale classes. The remedy is
   * the host's: deliver under a name this process has never seen.
   */
  NAME_COLLISION("name-collision"),
  ;

  internal companion object {
    /** The verdict [token] names, or null when this host does not know it. */
    fun ofToken(token: String): IosDeliveryVerdict? = entries.firstOrNull { it.token == token }
  }
}

/**
 * One parsed delivery verdict: `<verdict> <imageId> <epochMillis>`. [imageId] and [atUnixMs] are
 * diagnostic (which image answered, and when), so a verdict with missing or malformed trailing tokens
 * is still a verdict. [atUnixMs] does not tie a verdict to this delivery: the task deletes the previous
 * verdict before publishing and [awaitDeliveryAck] refuses an unchanged file, a mechanism with no clock
 * in it. A device stamp compared with a host clock would only work where the two share a wall clock.
 */
internal data class IosDeliveryAck(
  val verdict: IosDeliveryVerdict,
  val imageId: String? = null,
  val atUnixMs: Long? = null,
)

/**
 * Parses the container's single-line verdict file, or null when [raw] is absent, blank, or does not
 * start with a verdict token this host knows. Null means unknown and is never success. Only the first
 * non-blank line is read; the trailing tokens are optional.
 */
internal fun parseDeliveryAck(raw: String?): IosDeliveryAck? {
  val line = raw?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim() ?: return null
  val tokens = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
  val verdict = tokens.firstOrNull()?.let { IosDeliveryVerdict.ofToken(it) } ?: return null
  return IosDeliveryAck(
    verdict = verdict,
    imageId = tokens.getOrNull(1)?.takeIf { it.isNotBlank() },
    atUnixMs = tokens.getOrNull(2)?.toLongOrNull(),
  )
}

/**
 * Waits for the container to ack this delivery, or returns null if it does not within [timeoutMs].
 *
 * [staleText] is what the verdict file held before the payload was published. The caller deletes it
 * first; if the delete silently failed, an unchanged file is the previous delivery's verdict. Content
 * that differs from [staleText] but does not parse yet is a torn read and is re-polled until the
 * deadline. [now], [sleep] and [read] are injectable for tests.
 */
internal fun awaitDeliveryAck(
  staleText: String?,
  timeoutMs: Long = IOS_DELIVERY_ACK_TIMEOUT_MS,
  pollIntervalMs: Long = IOS_DELIVERY_ACK_POLL_MS,
  now: () -> Long = System::currentTimeMillis,
  sleep: (Long) -> Unit = { Thread.sleep(it) },
  read: () -> String?,
): IosDeliveryAck? = awaitContainerAck(
  staleText = staleText,
  timeoutMs = timeoutMs,
  pollIntervalMs = pollIntervalMs,
  now = now,
  sleep = sleep,
  read = read,
  parse = ::parseDeliveryAck,
)

/**
 * The ack loop, over whichever token space the caller asks about: the stale-text latch, the torn-read
 * re-poll, the deadline, and "an unknown token is not a verdict". [parse] is not shared, because the
 * two ack files exist to keep their vocabularies apart: a delta token read by the framework parser
 * would be an unknown token, a false negative.
 *
 * [timeoutMs] is a blind budget that cannot tell "the app took the payload and is one tick from
 * answering" from "nothing will ever answer", and a lost delta ack routes to the full leg, which
 * warm-restarts the app and ends the delta tier for the process. So a container may write a token that
 * is not a verdict ("taken, verdict withheld"); [working] recognises it and [workingGraceMs] extends the
 * wait. This cannot weaken anything:
 *  - it never answers: only [parse] returns, so without a real verdict the wait still ends in `null`;
 *  - it extends at most once and only forward, bounding the total at `timeoutMs + workingGraceMs`;
 *  - it is off by default: with `workingGraceMs = 0` (the framework leg) [working] is never called.
 */
internal fun <T : Any> awaitContainerAck(
  staleText: String?,
  timeoutMs: Long,
  pollIntervalMs: Long,
  now: () -> Long,
  sleep: (Long) -> Unit,
  read: () -> String?,
  parse: (String) -> T?,
  working: (String) -> Boolean = { false },
  workingGraceMs: Long = 0,
): T? {
  var deadline = now() + timeoutMs
  var extended = false
  while (true) {
    val text = runCatching(read).getOrNull()
    if (text != null && text.isNotBlank() && text != staleText) {
      parse(text)?.let { return it }
      // Not a verdict. If it is the container saying it took the delivery and owes one more tick, the
      // wait is no longer blind and may be extended, once and only forward. See [working].
      if (!extended && workingGraceMs > 0 && working(text)) {
        extended = true
        deadline = maxOf(deadline, now() + workingGraceMs)
      }
    }
    if (now() >= deadline) return null
    runCatching { sleep(pollIntervalMs) }.onFailure { return null }
  }
}

/**
 * Whether the app whose `Documents` is [documents] publishes an image identity, i.e. links a
 * `hotswan-ios` new enough to write a delivery verdict.
 *
 * The signal is the port file's `image=` line: `HotSwanReloadServer` writes the port file and the
 * container writes the `.ack`, but both ship in the same artifact, so an image line implies an acking
 * container. The line is written even when the socket bind fails (`-1` plus the image line) and is
 * invisible to [parseIosServerPort] ([parseIosServerImage]). One direction only: the line is the
 * root's, and its absence says nothing about the container. Use [iosDeliveryAckExpected].
 */
internal fun iosRuntimeReportsDeliveryAck(documents: File): Boolean =
  iosPortFileImageOrNull(documents) != null

/**
 * Whether a missing `.ack` must be read as a failure to prove: decides whether the marker-only row of
 * [iosDeliveryProof] may still print the `hotswan-ios: delivered ` success head.
 *
 * [iosRuntimeReportsDeliveryAck] reads the port file, written by `HotSwanReloadServer` (started by the
 * auto-injected `HotSwanReloadableRoot`), while the `.ack` is written by `HotSwanReloadContainer`. Two
 * components with different lifecycles, so an image line proves an acking container but its absence
 * proves nothing: the container writes its marker from `viewDidLoad`, before the hosted root's first
 * composition, and a root that never starts a server (a hand-rooted `ContentView.swift`, an entry that
 * throws) never gets a port file. Without a second signal, that state would print the IDE's success
 * string without contacting the device and clear the retry record.
 *
 * The second signal is free: a container that acked the previous delivery is a container that acks.
 * [previousDeliveryAck] is the verdict text the caller already read before deleting it (`staleAck`),
 * and it must parse. A pre-ack container never wrote one, so for it this returns exactly what
 * [iosRuntimeReportsDeliveryAck] returns.
 *
 * Residual: the host deletes the `.ack` before every delivery and the container clears it at boot, so
 * this witness is only one delivery deep and can flip back to false (the first delivery of a session,
 * or after a container was killed mid-`dlopen`). Closing that means persisting "this container acks" in
 * the per-simulator baseline sidecar [promoteBaselineFingerprint] writes.
 */
internal fun iosDeliveryAckExpected(documents: File, previousDeliveryAck: String?): Boolean =
  iosRuntimeReportsDeliveryAck(documents) || parseDeliveryAck(previousDeliveryAck) != null

/** What the full leg could prove about one delivery: the tri-state that replaces "marker exists". */
internal sealed interface IosDeliveryProof {

  /**
   * The payload reached the screen: the container acked `consumed`, or, on a pre-ack runtime, the
   * presence marker was there. The only state that prints the `hotswan-ios: delivered ` success head
   * and clears the delivery-retry record.
   *
   * [provenByAck] separates the two claims: `true` means the container itself said `consumed`; `false`
   * is the marker-only row of [iosDeliveryProof], where a file that outlives its writer is all there
   * is. Both print the success head, promote the baseline and clear the retry record (otherwise every
   * pre-ack app would be re-delivered on every save), but only an ack sets `reachedScreen` to `true`;
   * the marker sets `null`, which means "this leg cannot answer".
   */
  data class Consumed(val provenByAck: Boolean) : IosDeliveryProof

  /**
   * Consumption was disproven or could not be proven. [message] is the terminal outcome line, always
   * under the `hotswan-ios: delivery NOT consumed` head, which the IDE (`IosOutcomeMarkers.UNCONSUMED`)
   * counts as a reported, non-applied outcome and `resolveIosGradleFailureReason` excludes.
   */
  data class NotProven(val message: String) : IosDeliveryProof
}

/**
 * The delivery verdict, from the three facts the task can observe (the I/O is in
 * [HotReloadIosTask.deliverToSimulator]).
 *
 * | ack | marker | runtime acks | verdict |
 * |---|---|---|---|
 * | `consumed` | – | – | [IosDeliveryProof.Consumed] |
 * | any other | – | – | [IosDeliveryProof.NotProven], named per verdict |
 * | absent | absent | – | [IosDeliveryProof.NotProven] ([unconsumedDeliveryReport]) |
 * | absent | present | no | [IosDeliveryProof.Consumed]: marker-only inference for pre-ack runtimes |
 * | absent | present | yes | [IosDeliveryProof.NotProven] ([unprovenDeliveryReport]) |
 *
 * The fourth row keeps already-shipped apps (whose containers write no ack) from reporting every reload
 * as stale. It is the only green in the iOS leg with no device evidence behind it, so it is reachable
 * only when [runtimeReportsAck] is positively false, as decided by [iosDeliveryAckExpected]. Never
 * widen it.
 */
internal fun iosDeliveryProof(
  base: String,
  bundleId: String,
  udid: String,
  ack: IosDeliveryAck?,
  containerMarkerPresent: Boolean,
  runtimeReportsAck: Boolean,
): IosDeliveryProof = when {
  ack?.verdict == IosDeliveryVerdict.CONSUMED -> IosDeliveryProof.Consumed(provenByAck = true)
  ack != null && ack.verdict != IosDeliveryVerdict.NO_CONTAINER ->
    IosDeliveryProof.NotProven(unprovenDeliveryReport(base, bundleId, udid, ack.verdict, ack.imageId))
  // `no-container` and an absent marker are the same fact, with one report naming the entry-shape remedy.
  ack?.verdict == IosDeliveryVerdict.NO_CONTAINER || !containerMarkerPresent ->
    IosDeliveryProof.NotProven(unconsumedDeliveryReport(base, bundleId, udid))
  runtimeReportsAck ->
    IosDeliveryProof.NotProven(unprovenDeliveryReport(base, bundleId, udid, verdict = null, imageId = null))
  // The marker-only inference: see the fourth row above and [IosDeliveryProof.Consumed.provenByAck].
  else -> IosDeliveryProof.Consumed(provenByAck = false)
}

/**
 * The terminal outcome line for a delivery whose consumption was disproven ([verdict] non-null) or
 * could not be proven ([verdict] null: the container acks, and did not).
 *
 * Shares the `hotswan-ios: delivery NOT consumed` head with [unconsumedDeliveryReport]: that head is
 * the IDE's `IosOutcomeMarkers.UNCONSUMED` marker, so every outcome turns the reload red with no IDE
 * change, while the sentence after it differs per verdict because each cause has its own remedy. Never
 * re-spell the head to start with `hotswan-ios: delivered `, which is how the IDE decides the reload
 * succeeded.
 */
internal fun unprovenDeliveryReport(
  base: String,
  bundleId: String,
  udid: String,
  verdict: IosDeliveryVerdict?,
  imageId: String?,
): String {
  val cause = when (verdict) {
    IosDeliveryVerdict.ENTRY_MISSING ->
      "the reload container LOADED it but found no Compose entry it could re-invoke inside the new image " +
        "(entry-missing), so it had nothing to swap in. TWO causes, and in a multi-module project the " +
        "FIRST is the likely one: (1) this reload ran on a module that owns no entry — a UI/library " +
        "module's framework contains its own code and no `MainViewController`, so run the reload on the " +
        "module that produces your app's framework (the one your Xcode build phase embeds, typically " +
        "`:shared` / `:composeApp`) and it will carry this module's change with it; (2) the entry itself " +
        "cannot be re-invoked — it must be a top-level ZERO-ARGUMENT factory returning a UIViewController, " +
        "in a module the HotSwan plugin is applied to (e.g. " +
        "`fun MainViewController(): UIViewController = ComposeUIViewController { App() }`), and one that " +
        "takes Swift-supplied arguments cannot be re-invoked in a second Kotlin/Native image at all."
    IosDeliveryVerdict.ENTRY_THREW ->
      "the reload container loaded it and the app's Compose entry THREW while being constructed " +
        "(entry-threw), so the container ABANDONED the new image and kept the previous UI generation " +
        "rendering — which is why the screen did not change. The throw is in your own entry path (a DI " +
        "graph, an `init`, a top-level initializer that does not survive being run a second time); fix it " +
        "and save again, or rebuild and relaunch to run it from a cold start."
    IosDeliveryVerdict.EMBED_FAILED ->
      "the reload container resolved the entry but FAILED to embed its view controller (embed-failed), so " +
        "it kept the previous UI generation rendering. Rebuild and relaunch the app to apply this edit; if " +
        "it repeats, the entry is returning something the container cannot host as a child view controller."
    IosDeliveryVerdict.STALE_DELIVERY ->
      "the reload container REFUSED it without loading it (stale-delivery): the payload failed its " +
        "provenance check, i.e. it does not belong to the build this app is running. Nothing was " +
        "`dlopen`ed, so the previous UI generation is still what you see. This normally means a delivery " +
        "from an earlier build arrived late, or the app was relaunched from a different build than the one " +
        "Gradle just linked — rebuild and relaunch the app, then save again."
    IosDeliveryVerdict.NAME_COLLISION ->
      "the reload container had ALREADY adjudicated a framework called `$base` in this app process and " +
        "dropped this one unopened (name-collision). iOS cannot unload an image and Kotlin/Native bakes " +
        "the ObjC class prefix from the base name, so a second framework under a name already in use " +
        "would resolve the STALE classes. Every reload needs a base name this app process has never " +
        "seen: the IDE mints one per reload automatically, and on the CLI pass " +
        "`$IOS_BASE_NAME_CLI_HINT`. Relaunching the app also clears the used-name set."
    IosDeliveryVerdict.NO_CONTAINER, IosDeliveryVerdict.CONSUMED, null ->
      "the reload container never reported what it did with it. This app's runtime DOES report a delivery " +
        "verdict (its Documents/$HOTSWAN_PORT_FILE_NAME names the running image), so a missing verdict " +
        "means the container did not finish loading the payload within " +
        "${IOS_DELIVERY_ACK_TIMEOUT_MS / 1000}s — it may be paused in the debugger, backgrounded, or stuck " +
        "in a `dlopen` — and HotSwan will not claim an edit reached the screen when nothing said it did. " +
        "Bring the app to the foreground and save again."
  }
  return "hotswan-ios: delivery NOT consumed — $base.framework was delivered to simulator $udid " +
    "(bundle $bundleId), but $cause " +
    (imageId?.let { "(reported by image $it) " } ?: "") +
    "Your edit is NOT on screen. This delivery is recorded as unconsumed, so the framework is " +
    "re-delivered on every following full reload until a container consumes one."
}

/** Captured result of a short-lived external process (`clang` / `xcrun` / `simctl`). */
internal class HotswanProcResult(val exit: Int, val out: String, val err: String)

/**
 * How one simulator's app data-container path was obtained this reload.
 *
 * @property path what `get_app_container` answered, possibly an earlier reload's spawn replayed from
 *   the daemon memo. Empty only when [spawn] failed.
 * @property spawnedAtUnixMs when the `simctl` spawn that first produced [path] ran, kept through a memo
 *   hit so the memo's TTL keeps measuring from the last real lookup.
 * @property spawn the process result, or `null` when the memo answered; the call site uses that to know
 *   the lookup cannot have failed.
 */
internal class IosContainerResolution(
  val path: String,
  val spawnedAtUnixMs: Long,
  val spawn: HotswanProcResult?,
)

/**
 * Runs [command] and collects stdout and stderr separately under an enforced [timeoutSec]. Never
 * throws: a spawn failure returns exit `-1` with the message on [HotswanProcResult.err].
 *
 * Both pipes are drained concurrently on daemon threads while the caller waits. Reading them in turn
 * would make the timeout decorative: `readBytes()` blocks until EOF, which a wedged `simctl` never
 * produces, and draining stdout while the child fills its stderr buffer deadlocks the child. Only
 * closing the child's end of the pipe unblocks a reader, so a child that outlives the deadline is
 * `destroyForcibly()`d, which also lets the drains finish. A timed-out run reports exit `-1` and says
 * so in [HotswanProcResult.err].
 */
internal fun runProcess(command: List<String>, timeoutSec: Long): HotswanProcResult {
  var started: Process? = null
  return try {
    val process = ProcessBuilder(command).redirectErrorStream(false).start()
    started = process
    val out = StringBuilder()
    val err = StringBuilder()
    val drainOut = drainStreamOnDaemon(process.inputStream, out, "hotswan-proc-out")
    val drainErr = drainStreamOnDaemon(process.errorStream, err, "hotswan-proc-err")
    val exited = process.waitFor(timeoutSec, TimeUnit.SECONDS)
    if (!exited) process.destroyForcibly()
    // `join` publishes each builder's writes to this thread; bounded so a stuck drain cannot hang here.
    drainOut.join(2_000)
    drainErr.join(2_000)
    HotswanProcResult(
      exit = if (exited) runCatching { process.exitValue() }.getOrDefault(-1) else -1,
      out = out.toString(),
      err = if (exited) {
        err.toString()
      } else {
        err.toString() + "hotswan: `" + command.firstOrNull().orEmpty() +
          "` did not finish within ${timeoutSec}s and was killed"
      },
    )
  } catch (e: Exception) {
    started?.destroyForcibly()
    HotswanProcResult(-1, "", e.message ?: e.javaClass.simpleName)
  }
}

/** One pipe, drained on a daemon thread so neither pipe can block the other or the deadline. */
private fun drainStreamOnDaemon(stream: java.io.InputStream, into: StringBuilder, name: String): Thread {
  val thread = Thread({
    runCatching { stream.reader(Charsets.UTF_8).use { into.append(it.readText()) } }
  }, name)
  thread.isDaemon = true
  thread.start()
  return thread
}

/**
 * Splits a `-PhotswanIosUdid` value into individual simulator UDIDs. The IDE passes all selected
 * `iossim:<UDID>` devices as one comma-separated value; blanks (null, a trailing comma, whitespace) are
 * dropped.
 */
internal fun parseIosUdids(raw: String?): List<String> =
  raw?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

//
// A simulator that is not booted is an ordinary state, not an error. The IDE hands the reload every
// selected `iossim:` device, and `xcrun simctl get_app_container` on a shut-down one exits non-zero; the
// pure helpers below decide, word the note and build the failure text for that case.
//

/** What `xcrun simctl` says about one simulator; see [HotReloadIosTask.simulatorStatus]. */
internal sealed interface IosSimStatus {

  /** `simctl` knows this simulator and reports [state] verbatim (`Booted`, `Shutdown`, `Booting`, …). */
  data class Known(val state: String) : IosSimStatus

  /** `simctl` ran and lists no such simulator: deleted, or a device selection that outlived it. */
  object Absent : IosSimStatus

  /**
   * `simctl` could not be asked (no Xcode, a timeout, a non-zero exit). Not a state: the caller keeps
   * its original hard failure rather than blame a simulator it never managed to query.
   */
  object Undetermined : IosSimStatus
}

/**
 * The state `xcrun simctl list devices [<udid>]` reports for [udid], or null when it lists no such
 * device.
 *
 * The row is `    <name> (<udid>) (<state>) [(unavailable, …)]`, so the state is the first
 * parenthesised group after the UDID. Anchoring on the UDID keeps a name with parentheses
 * (`iPhone 16 (work)`) from being read as the state, and taking the first group drops a trailing
 * `(unavailable, …)`. Case-insensitive, since nothing guarantees the host and `simctl` agree on UDID
 * casing.
 */
internal fun parseSimulatorState(listOutput: String, udid: String): String? {
  val marker = "($udid)"
  for (line in listOutput.lineSequence()) {
    val at = line.indexOf(marker, ignoreCase = true)
    if (at < 0) continue
    val rest = line.substring(at + marker.length)
    val open = rest.indexOf('(')
    val close = if (open < 0) -1 else rest.indexOf(')', open)
    return if (close < 0) null else rest.substring(open + 1, close).trim().takeIf { it.isNotEmpty() }
  }
  return null
}

/** Why a simulator could not be reached, and what to do about that reason. See [iosSimulatorUnreachable]. */
internal data class IosSimUnreachable(val reason: String, val remedy: String)

/**
 * Why this simulator cannot be reached at all, or null when the delivery failure is a genuine error the
 * task must still throw.
 *
 * `Booted` gives null: a container lookup that failed on a running simulator failed for a real reason
 * (the app is not installed, a wrong bundle id). [IosSimStatus.Undetermined] gives null too: an
 * unanswerable state question is never upgraded into a diagnosis. The remedy travels with the reason,
 * because "boot it" fits a shut-down simulator and not a UDID that no longer exists.
 */
internal fun iosSimulatorUnreachable(udid: String, status: IosSimStatus): IosSimUnreachable? = when (status) {
  is IosSimStatus.Known ->
    if (status.state.equals("Booted", ignoreCase = true)) {
      null
    } else {
      IosSimUnreachable(
        reason = "it is ${status.state}, not Booted",
        remedy = "Boot it (`xcrun simctl boot $udid`) and launch the app on it to include it in the reload.",
      )
    }
  IosSimStatus.Absent -> IosSimUnreachable(
    reason = "no simulator with this UDID exists any more (deleted, or a stale selection)",
    remedy = "Nothing can be delivered to it; un-tick it in HotSwan's device popup to stop targeting it.",
  )
  IosSimStatus.Undetermined -> null
}

/**
 * The per-simulator skip note, under [IOS_DIAGNOSTIC_NOTE_HEAD] so the IDE streams it and never picks
 * it as a failure reason. It names the simulator and the state, since otherwise the skipped one is
 * never mentioned. It does not claim the reload ran elsewhere: the same note is emitted when every
 * simulator is skipped, so "the reload ran on the booted simulator(s) you selected" would be false in
 * exactly the run that went red. The outcome is stated once, by the success line or
 * [iosNoReachableSimulatorMessage].
 */
internal fun iosSimulatorSkipNote(udid: String, unreachable: IosSimUnreachable): String =
  "simulator $udid was SKIPPED — ${unreachable.reason}. ${unreachable.remedy}"

/**
 * The leg's failure when no selected simulator could be reached: nothing was reloaded, so this is a
 * real red, naming every simulator and its state. Not under [IOS_DIAGNOSTIC_NOTE_HEAD] and carrying
 * none of the IDE's success, fallback or outcome heads, so `resolveIosGradleFailureReason` picks this
 * line.
 *
 * The remedy leads with booting, which makes this save reach the simulator; un-ticking comes second, as
 * the way to stop targeting iOS. Every selected but not visible device has its own row in the tool
 * window (`HotSwanToolWindow.offlineSelectedTargets`), so un-ticking works for a deleted UDID too.
 */
internal fun iosNoReachableSimulatorMessage(
  unreachable: Map<String, String>,
  bundleId: String,
): String {
  val listed = unreachable.entries.joinToString("; ") { (udid, reason) -> "$udid ($reason)" }
  return "hotswan-ios: nothing was reloaded — not one of the ${unreachable.size} selected simulator(s) " +
    "is booted: $listed. Boot the simulator running `$bundleId` (`xcrun simctl boot <udid>`) and launch " +
    "the app on it, then save again. Each selected simulator has its own row in HotSwan's device popup " +
    "even while it is not booted (`iOS Simulator <udid> (not booted)`) — un-tick it there to stop " +
    "targeting iOS."
}

/**
 * The `buildSettings = { … }` blocks of a pbxproj, each as its own slice. Not a character window around
 * the hit, which would bleed into a neighbouring configuration block (a Mac block near an iOS one would
 * read as iOS); a settings block is the unit Xcode scopes a platform to.
 */
private fun pbxBuildSettingsBlocks(pbxproj: String): List<String> =
  pbxproj.split("buildSettings = {").drop(1).map { it.substringBefore("};") }

/** `true` when this build-settings block describes an **iOS** configuration. */
private fun pbxBlockTargetsIos(block: String): Boolean =
  Regex("""SDKROOT\s*=\s*"?iphone""", RegexOption.IGNORE_CASE).containsMatchIn(block) ||
    Regex("""SUPPORTED_PLATFORMS\s*=\s*"?[^";]*iphone""", RegexOption.IGNORE_CASE).containsMatchIn(block)

/**
 * The first usable app id in [text], scanning every match: the first can be a test target or an
 * unresolved `$(…)` reference.
 */
private fun pbxAppBundleId(text: String): String? =
  Regex("""PRODUCT_BUNDLE_IDENTIFIER\s*=\s*"?([^";\s]+)"?\s*;""")
    .findAll(text)
    .map { it.groupValues[1] }
    .firstOrNull { it.isNotBlank() && !it.contains("$(") && !it.contains("test", ignoreCase = true) }

internal fun parseBundleIdFromPbxproj(pbxproj: String): String? {
  val blocks = pbxBuildSettingsBlocks(pbxproj)
  val fromBlocks = blocks.mapNotNull { block -> pbxAppBundleId(block)?.let { it to pbxBlockTargetsIos(block) } }
  fromBlocks.firstOrNull { (_, ios) -> ios }?.let { return it.first }
  fromBlocks.firstOrNull()?.let { return it.first }
  // A pbxproj with no `buildSettings = {` wrapper (hand-written fixtures, unusual generators): fall
  // back to the whole-file first match.
  return pbxAppBundleId(pbxproj)
}

/**
 * Resolves `${VAR}` and `$(VAR)` xcconfig references in a raw `PRODUCT_BUNDLE_IDENTIFIER` against the
 * project's `*.xcconfig` files (searched under [projectDir], bounded). Compose Multiplatform templates
 * set `PRODUCT_BUNDLE_IDENTIFIER = "${BUNDLE_ID}${TEAM_ID}"` and define the variables in a
 * `Config.xcconfig`; unresolved, that literal reaches `simctl` and every delivery fails. Unknown
 * variables are left intact, so the caller rejects the id and emits the actionable "configure the
 * bundle id" error.
 */
internal fun resolveXcconfigVars(rawId: String, projectDir: File?): String {
  // Xcode accepts `${VAR}` and `$(VAR)` interchangeably and real templates use both;
  // [isResolvedBundleId] rejects an id left with either form.
  if ((!rawId.contains("\${") && !rawId.contains("$(")) || projectDir == null || !projectDir.isDirectory) {
    return rawId
  }
  val vars = LinkedHashMap<String, String>()
  projectDir.walkTopDown()
    .onEnter { it.name != "build" && !it.name.startsWith(".") }
    .maxDepth(4)
    .filter { it.isFile && it.extension == "xcconfig" }
    .forEach { cfg ->
      runCatching { cfg.readLines() }.getOrDefault(emptyList()).forEach { line ->
        val t = line.substringBefore("//").trim()
        val eq = t.indexOf('=')
        if (eq > 0 && !t.startsWith("#")) {
          val k = t.substring(0, eq).trim()
          val v = t.substring(eq + 1).trim()
          // First definition wins; xcconfig keys are the usual identifier shape.
          if (k.matches(Regex("[A-Za-z0-9_]+")) && k !in vars) vars[k] = v
        }
      }
    }
  var out = rawId
  for ((k, v) in vars) out = out.replace("\${$k}", v).replace("$($k)", v)
  return out
}

/**
 * `PRODUCT_BUNDLE_IDENTIFIER` as declared in an xcconfig, or null.
 *
 * The Kotlin Multiplatform wizard layout keeps the key out of the pbxproj entirely: the target has a
 * `baseConfigurationReference` to `Configuration/Config.xcconfig`, and the id lives only there:
 *
 * ```
 * TEAM_ID=
 * PRODUCT_BUNDLE_IDENTIFIER=com.example.app$(TEAM_ID)
 * ```
 *
 * Accepts `KEY = value`, `KEY=value` and `//` comments; the value is returned as written, and variable
 * resolution stays [resolveXcconfigVars]' job.
 */
internal fun parseBundleIdFromXcconfig(text: String): String? = text.lineSequence()
  .map { it.substringBefore("//").trim() }
  .filterNot { it.isEmpty() || it.startsWith("#") }
  .mapNotNull { line ->
    // The separator is the first `=` outside any `[…]`: `PRODUCT_BUNDLE_IDENTIFIER[sdk=iphoneos*] = x`
    // is a legal conditional declaration that a naive `indexOf('=')` splits inside the condition.
    var depth = 0
    var eq = -1
    for ((i, ch) in line.withIndex()) {
      when (ch) {
        '[' -> depth++
        ']' -> depth--
        '=' -> if (depth == 0) { eq = i }
      }
      if (eq >= 0) break
    }
    if (eq <= 0) return@mapNotNull null
    val key = line.substring(0, eq).trim()
    if (key.substringBefore('[').trim() != "PRODUCT_BUNDLE_IDENTIFIER") return@mapNotNull null
    line.substring(eq + 1).trim().trim('"').takeIf { it.isNotEmpty() }
  }
  .firstOrNull()

/** True iff [id] is a delivery-ready bundle id: non-blank and carrying no unresolved var reference. */
internal fun isResolvedBundleId(id: String): Boolean =
  id.isNotBlank() && !id.contains("\${") && !id.contains("$(")

/**
 * The first `PRODUCT_BUNDLE_IDENTIFIER` declared by any `*.xcconfig` under [projectDir], or null. Same
 * bounded walk as [resolveXcconfigVars], so both agree about which files are this project's
 * configuration.
 */
private fun xcconfigBundleIdIn(projectDir: File?): String? {
  if (projectDir == null || !projectDir.isDirectory) return null
  return projectDir.walkTopDown()
    .onEnter { it.name != "build" && !it.name.startsWith(".") }
    .maxDepth(4)
    .filter { it.isFile && it.extension == "xcconfig" }
    .mapNotNull { cfg -> runCatching { parseBundleIdFromXcconfig(cfg.readText()) }.getOrNull() }
    .firstOrNull()
}

/**
 * Best-effort bundle id detection: scans [root] (bounded, skipping build/.git/.gradle) for a
 * `*.xcodeproj/project.pbxproj`, takes the first app id from it (or, when it declares none, from the
 * project's xcconfig files) and resolves variable references. Returns the first id that fully
 * resolves, or null, in which case callers emit a clear "configure the bundle id" error.
 */
internal fun autodetectBundleId(root: File): String? =
  root.walkTopDown()
    .onEnter { it.name != "build" && it.name != ".git" && !it.name.startsWith(".gradle") }
    .maxDepth(6)
    .filter { it.isFile && it.name == "project.pbxproj" && it.parentFile?.extension == "xcodeproj" }
    .mapNotNull { pbx ->
      runCatching {
        // pbx = <proj>.xcodeproj/project.pbxproj → the xcconfigs live under <proj>.xcodeproj's parent.
        val projectDir = pbx.parentFile?.parentFile
        // The pbxproj is authoritative when it has the key; only when it declares none are the
        // xcconfig files asked.
        (parseBundleIdFromPbxproj(pbx.readText()) ?: xcconfigBundleIdIn(projectDir))
          ?.let { resolveXcconfigVars(it, projectDir) }
          ?.takeIf { isResolvedBundleId(it) }
      }.getOrNull()
    }
    .firstOrNull()

//
// iOS op-stream reload socket fast path (pure, unit-tested without a live simulator).
//
// A Kotlin/Native app running the op-stream reload server binds a loopback port (8601–8620) and writes
// it to `<app-container>/Documents/hotswan_v2_port`. When that server is reachable and an op-stream
// manifest exists, the `[0x1B][size][payload]` reload frame (encoded by the shared `:protocol` codec)
// is pushed to it and the warm-restart framework copy is skipped. Every failure degrades to
// `NotApplicable`/`Failed`, so the caller falls back to the copy; the helper never throws.
//

/** Outcome of the socket fast path. Never thrown: the caller falls back to the framework copy. */
internal sealed interface OpStreamPushResult {
  /**
   * The server accepted and installed the op-streams (`0x1C` Ok) on [port]; skip the framework copy.
   *
   * [pushedCount] is how many streams the request carried, and [incidentallyRejected] names those the
   * device refused that the reload did not depend on (an unchanged composable whose op ids the runtime's
   * registries lack; it keeps its correct compiled baseline). "Applied" means every stream the edit
   * needed is live; a rejection that mattered becomes [Failed] (see [verifyPushLanded]).
   */
  data class Applied(
    val installedCount: Int,
    val port: Int,
    val pushedCount: Int = installedCount,
    val incidentallyRejected: List<String> = emptyList(),
    /**
     * A wire-protocol skew the device stated, or `""` when the peer agreed or said nothing (see
     * [iosWireSkewNote] for why silence is right then).
     */
    val wireSkewNote: String = "",
    /**
     * Why the device declined them: the `". The app's reason(s): <decl>: <reason>; …"` clause
     * [deviceRejectionReasons] renders for a blocking refusal, or `""` when the device reported none.
     * Appended to the `hotswan-ios: the app declined …` line, never rewriting its head: that head is the
     * IDE's fold key (`IosOutcomeMarkers.DECLINED`) and is on its never-a-failure-reason list.
     */
    val incidentallyRejectedReasons: String = "",
    /**
     * What the device's composition then did with the push, or `null` when nothing answered (an older
     * runtime, an unreachable app, or a caller that does not ask). See [IosRenderConfirm] and
     * [iosRenderVerdict]. Separate from [installedCount], which is what the `0x1C` reply said, and
     * rendered as a separate sentence so a green about one is never read as a green about the other.
     */
    val renderConfirm: IosRenderConfirm? = null,
    /**
     * True when nothing was pushed and the device instead dropped [installedCount] blocks
     * ([iosSettleRevertByUninstall]). The render confirm is asked only of pushed bodies.
     */
    val settledByUninstall: Boolean = false,
    /**
     * The state-loss note for this push, or null. Carried on the result because the health poll that
     * can answer it runs where the push is sent, and the line that prints it runs where the outcome is
     * reported.
     */
    val stateResetNote: String? = null,
    /** The unsaveable-state note for this push, or null. Carried like [stateResetNote]. */
    val unsaveableStateNote: String? = null,
    /**
     * This push's own throw stopped the composition, or null. The push stands, and its report folds this
     * into the render caveat, as the delta arm does.
     */
    val compositionStoppedNote: String? = null,
    /**
     * A zero-update proven to be nothing to do: no declaration moved, and every shard the gate read
     * proves the app runs what it describes ([launchRecordProves]). Printed as `route=noop`, which the IDE
     * shows as "nothing to reload" instead of the red any other zero earns.
     */
    val noOpProven: Boolean = false,
    /**
     * Literal patches a proven no-op had the app drop: files back at the installed build's text read
     * every literal at its compiled default, so a patch still held would show a value the source no
     * longer has.
     */
    val literalPatchesDropped: Int = 0,
    /**
     * The source files of the declarations this push left running an installed body
     * ([installedSourcesOf]). An instant push carries every covered declaration that differs from the
     * install, and an installed body reads its constants from the op-stream, where a literal patch never
     * reaches, so the IDE's literal fast path must know every such file.
     */
    val installedSources: List<String> = emptyList(),
    /** The lines of [iosLiteralStateLines] for every stream left running, empty when it cannot be told. */
    val literalState: List<String> = emptyList(),
  ) : OpStreamPushResult

  /**
   * The fast path does not apply (no port file, no manifest, server unreachable): fall back.
   *
   * [appUnreachable] separates a gate refusal (a live app declining a payload) from silence (no port
   * file, nothing listening, a connect that threw). Only silence can mean the simulator stopped, and
   * only it may spend a `simctl` spawn asking ([iosMemoNeedsStateQuestion]). A flag, not a
   * reason-string match, because the reasons are user-facing prose.
   */
  data class NotApplicable(
    val reason: String,
    val appUnreachable: Boolean = false,
    /**
     * What the declaration gate saw, when that is what refused; `null` on every other refusal, which
     * keeps the delta tier out of reloads it has no business in. Only the gate refusal has established
     * that every manifest is present, parseable, unambiguous and not positively out of date, and named
     * which declarations moved; the other refusals are about the evidence, not the edit.
     */
    val deltaCandidate: IosDeltaCandidate? = null,
    /**
     * The compile that just ran did not see the code on disk ([ManifestProvenance.NotCurrent]): the one
     * refusal that condemns the warm-restart leg too. Every other `NotApplicable` is about the edit, and
     * the full leg relinks every module so the edit lands. This one is about the build: if the manifest
     * does not describe the source, neither does the klib beside it, and the warm restart relinks that
     * klib (for example a build-cache hit carrying a previous variant). A flag rather than a
     * reason-string match, like [appUnreachable].
     */
    val buildOutputStale: Boolean = false,
    /**
     * The gate allowed the instant push and only a resident save's rule sent this edit to the delta, so
     * when that delta does not apply, the save goes back to the instant reload, not the full one.
     */
    val instantAllowed: Boolean = false,
  ) : OpStreamPushResult

  /**
   * The server was reached but the push did not fully land: it answered `RestartRequired`/`Failed`, or
   * answered `Ok` while refusing a stream the edit depended on ([verifyPushLanded]). Both fall back, so
   * the warm restart applies the edit instead of a false success.
   */
  data class Failed(val reason: String) : OpStreamPushResult
}

/**
 * The three-way delivery branch [HotReloadIosTask.deliverToSimulator] takes after a socket push:
 *  - [APPLIED]: the socket installed the op-streams; the reload is live, skip the copy;
 *  - [FALLBACK]: the link-free fast task's push did not apply; there is no framework to copy, so
 *    signal "fast-path unavailable" and stop (the IDE retries with the full task);
 *  - [COPY]: the full task's push did not apply; fall through to the warm-restart framework copy.
 */
internal enum class FastDecision { APPLIED, FALLBACK, COPY }

/**
 * The one refusal the full leg may not ignore: the failure message when the build that just ran did not
 * compile the code on disk, or `null` when this reload may proceed.
 *
 * [fastPathDecision] routes every non-`Applied` push on the full task to [FastDecision.COPY], which is
 * safe for refusals about the edit, because the warm restart relinks every module. It is not safe for
 * `NotCurrent` provenance: the klib beside that manifest is stale too, so the leg would deliver the
 * previous code under a complete success report. The fast leg needs nothing here: its
 * [FastDecision.FALLBACK] copies nothing, and a stale-provenance `NotApplicable` carries no
 * [OpStreamPushResult.NotApplicable.deltaCandidate], so the delta tier is closed too.
 *
 * The message names both ways a build gets here, since the host cannot tell them apart.
 */
internal fun iosStaleBuildOutputRefusal(push: OpStreamPushResult, fastPathOnly: Boolean): String? {
  if (fastPathOnly) return null
  val notApplicable = push as? OpStreamPushResult.NotApplicable ?: return null
  if (!notApplicable.buildOutputStale) return null
  return "hotswan-ios: refusing this reload — the build that just ran did not compile the code now on " +
    "disk (${notApplicable.reason}). Every leg of this reload, the warm restart included, would deliver " +
    "the PREVIOUS version of that file and report success, so nothing was delivered. Two builds reach " +
    "this: the file changed while the build was running, in which case simply save again and the next " +
    "reload carries it; or Gradle's build cache returned an entry that does not match this source, in " +
    "which case run the module's compile once with --rerun (or the reload with --no-build-cache) to " +
    "replace it."
}

/**
 * Picks the delivery branch: [OpStreamPushResult.Applied] gives [FastDecision.APPLIED]; a `Failed` or
 * `NotApplicable` gives [FastDecision.FALLBACK] under [fastPathOnly] (nothing to copy) and
 * [FastDecision.COPY] otherwise.
 */
internal fun fastPathDecision(push: OpStreamPushResult, fastPathOnly: Boolean): FastDecision =
  when (push) {
    is OpStreamPushResult.Applied -> FastDecision.APPLIED
    is OpStreamPushResult.Failed, is OpStreamPushResult.NotApplicable ->
      if (fastPathOnly) FastDecision.FALLBACK else FastDecision.COPY
  }

/**
 * Whether this reload must stop and ask `simctl` what state the simulator is in.
 *
 * The container lookup answers two questions with one spawn: where the app's data container is and,
 * implicitly, whether the simulator is alive (`get_app_container` on a shut-down simulator exits 149,
 * which [HotReloadIosTask.deliverToSimulator] turns into the named refusal
 * `it is Shutdown, not Booted`). A memo hit skips the spawn and with it the second question, and the
 * memo's on-disk check cannot close that gap: a shut-down simulator's containers keep their `Documents`
 * directories on the host.
 *
 * So ask when [fromMemo] and the app answered with silence
 * ([OpStreamPushResult.NotApplicable.appUnreachable]). A spawn that succeeded already proved the
 * simulator answers, and a failed one already asks. A gate refusal is a live app replying, the ordinary
 * case, so asking there would put a spawn back on the common path. A booted simulator running the app
 * never reaches this.
 */
internal fun iosMemoNeedsStateQuestion(fromMemo: Boolean, push: OpStreamPushResult): Boolean =
  fromMemo && push is OpStreamPushResult.NotApplicable && push.appUnreachable

/**
 * The [FastDecision.FALLBACK] sentence, true for whichever caller ran the task.
 *
 * The fall-back to the full reload is performed by the IDE in a second Gradle invocation (keyed on this
 * line's head, with a freshly minted `-PhotswanIosBaseName`). A CLI user running
 * `hotswanReload<Target>Fast` alone gets no second step and, since `registerIosSimulatorReloadLeg` needs
 * that property, no full task in the build. So [fullReloadInThisBuild] picks the sentence:
 *  - `true` (the IDE's second step, or a CLI run with `-PhotswanIosBaseName`): "falling back to the
 *    full reload";
 *  - `false`: says this leg did not update the simulator and offers the exact command, "if nothing else
 *    runs one". That branch also fires on the IDE's first step, which withholds the property; the task
 *    cannot tell whether a caller will follow up, so the remedy is conditional rather than an order.
 *
 * The head is the same in both branches, `hotswan-ios: instant reload unavailable (<reason>)`, which the
 * IDE matches (`IOS_FAST_MISS_LINE`, `IosOutcomeMarkers.NEVER_A_FAILURE_REASON`). One line, so the IDE's
 * line-scoped regexes capture it whole.
 */
internal fun fastFallbackReport(
  reason: String,
  fullReloadInThisBuild: Boolean,
  fullReloadTaskPath: String?,
): String {
  val head = "hotswan-ios: instant reload unavailable ($reason)"
  if (fullReloadInThisBuild) return "$head — falling back to the full reload"
  val command = fullReloadTaskPath?.takeIf { it.isNotBlank() }
    ?.let { "`./gradlew $it $IOS_BASE_NAME_CLI_HINT`" }
    ?: "the full `hotswanReload<Target>` task with `$IOS_BASE_NAME_CLI_HINT`"
  val remedy = " If nothing else runs one — the IDE's reload action does, in a second invocation — " +
    "run $command."
  return "$head — the simulator was NOT updated by this leg: this build has no full reload to fall " +
    "back to." + remedy
}

/**
 * The `-PhotswanIosBaseName` a CLI user should paste: a name that cannot collide. A name the running app
 * already loaded makes the container drop the delivery ([IosDeliveryVerdict.NAME_COLLISION]), and the
 * user has no easy way to see which names are used. `$(date +%s)` gives a monotonic, all-digit suffix,
 * unique per typed invocation; the constant `hotswanreload` prefix keeps the base name lowercase and
 * starting with a letter, as Kotlin/Native requires.
 */
internal const val IOS_BASE_NAME_CLI_HINT: String =
  "-PhotswanIosBaseName=hotswanreload\$(date +%s)"

/**
 * The only shape of `-PhotswanIosBaseName` for which Kotlin/Native's ObjC class-name prefix stays an
 * injective function of the name: lowercase ASCII letters and digits, starting with a letter.
 */
private val IOS_BASE_NAME_SAFE: Regex = Regex("[a-z][a-z0-9]*")

/**
 * Why an unvalidated `-PhotswanIosBaseName` would be a silent stale reload reported green.
 *
 * Two reloads in one app process must carry distinct ObjC class names: `dlclose` is a no-op on iOS and
 * the first image to register a class name wins. The base name is not the prefix, though. Kotlin/Native
 * derives it with `ObjCExportNamerKt.abbreviate(name)` (in `kotlin-native-compiler-embeddable`), which
 * upper-cases the first character, rewrites `-` and `.` to `_`, keeps only the first character and the
 * upper-case ones, and uses that as the prefix whenever it is at least 3 characters long. So
 * `hotswanreloadMD3` and `hotswanreloadMD4` both become `HMD`, every exported class of the second image
 * collides with the first, and the runtime's [IosDeliveryVerdict.NAME_COLLISION] guard (keyed on the
 * bundle name, which differs) refuses nothing.
 *
 * IDE-minted names and [IOS_BASE_NAME_CLI_HINT] are already inside the safe set, so this only turns a
 * hand-picked name from a silent wrong answer into a loud, actionable failure.
 *
 * @return `null` when [baseName] is safe, otherwise the message to fail the build with.
 */
internal fun iosReloadBaseNameRejection(baseName: String): String? {
  if (IOS_BASE_NAME_SAFE.matches(baseName)) return null
  return "hotswan-ios: -PhotswanIosBaseName='$baseName' is not a usable reload framework name — it must " +
    "match [a-z][a-z0-9]* (lowercase ASCII letters and digits, starting with a letter). Kotlin/Native " +
    "derives the reload framework's ObjC class-name PREFIX from this name by abbreviating it: '-' and " +
    "'.' both fold to '_', and a name carrying two or more upper-case characters collapses to JUST those " +
    "characters, so e.g. 'hotswanreloadMD3' and 'hotswanreloadMD4' both become the prefix 'HMD'. Two " +
    "reloads would then register identical ObjC class names in one app process; because dlclose is a " +
    "no-op on iOS the FIRST image keeps winning, so the screen silently shows STALE code while the " +
    "reload reports success. Use $IOS_BASE_NAME_CLI_HINT."
}

//
// Silent-stale safety gate (pure, unit-tested). The socket fast path ships only the converted
// composables in the manifest's `composables[]`; a bailed composable, or a helper or `val` a composable
// depends on, is absent, so a push carrying nothing for such an edit would report `Applied` over a stale
// screen. The gate refuses the fast path unless every changed top-level declaration (against the last
// framework-copy baseline) is a covered composable the push carries; a miss falls back (the fast task)
// or copies (the full task), so the edit is never silently dropped.
//

/**
 * One `reloadableDecls[]` entry read back from the manifest.
 *
 * [sigFp] is the signature-span digest of a covered composable, carried beside the total [fp]. `null`
 * means the manifest does not say (an uncovered declaration, or an older manifest); see
 * [fastReloadGate] for why `null` reads as "cannot prove the socket can carry this edit", never "the
 * signature held".
 */
internal data class ReloadableDecl(
  val key: String,
  val fp: String,
  val covered: Boolean,
  val sigFp: String? = null,
  /**
   * The source file this declaration was compiled from, or `null` when the manifest predates the field.
   * Not yet used by the gate; meant to let the `removed` rule tell a declaration deleted from the source
   * from one whose file was not recompiled. `null` must keep meaning "unknown", which for this gate is
   * refuse, the opposite polarity of the literal path's fail-open.
   */
  val source: String? = null,
  /**
   * For a file-private declaration (a top-level `private` function or property), the sorted keys of the
   * rows that reference it; `null` otherwise or for an older manifest. See [admittedPrivate].
   */
  val callers: List<String>? = null,
  /**
   * The literal keys this covered declaration's op-stream reads as constants, which a literal patch
   * cannot reach there; `null` without literal reads or for an older manifest (see
   * [iosLiteralStateLines]).
   */
  val blindLiterals: List<String>? = null,
  /** The keys its op-stream reads through the overlay; `null` as for [blindLiterals]. */
  val literalReads: List<String>? = null,
  /** Of [literalReads], the literals of the declaration's own body, which no compiled code reads while it is installed. */
  val literalOwn: List<String>? = null,
  /** The paths of other files whose literals its op-stream reads as constants; `null` as for [blindLiterals]. */
  val literalForeign: List<String>? = null,
)

/**
 * File name of the reloadable-adapter subject manifest, a sibling of `op-stream-manifest.json` under
 * `<module>/build/generated/hotswan-v2/` (kept in sync with `AdapterSubjectsManifestWriter.RELATIVE_PATH`
 * in `:interpreter-compiler`, which is not on this module's classpath). It names the composables the
 * adapter turned into `HotSwanBlocks.blockFor` sites, which separates a reloadable covered composable
 * from a covered but bailed one.
 */
internal const val ADAPTER_SUBJECTS_FILE_NAME: String = "op-stream-adapter-subjects.json"

/**
 * File name of the registered-id sidecar, another sibling of `op-stream-manifest.json` (kept in sync
 * with `ExitRegistrarManifestWriter.IDS_FILE_NAME` in `:interpreter-compiler` and
 * `InterpreterCompilerGradlePlugin.EXIT_REGISTRY_IDS_MANIFEST_RELATIVE_PATH`). Read beside each manifest,
 * like [ADAPTER_SUBJECTS_FILE_NAME], so the manifest list yields the cross-module union for free; a
 * partial union would make the audit report divergences for every legitimate cross-module id.
 */
internal const val EXIT_REGISTRY_IDS_FILE_NAME: String = "exit-registry-ids.json"

/**
 * File name of the gate-baseline shard, a sibling of `op-stream-manifest.json`.
 *
 * A shard mirrors one manifest: the fingerprints of that module's own `reloadableDecls` as of the last
 * delivery that refreshed the device. The gate reads the union of the shards of the manifests it reads,
 * and a delivery promotes every shard in its set, so `:app:shared`'s framework copy (which relinks the
 * whole dependency graph) also re-seeds `:app:ui-components`' shard, the one that module's own reload
 * task reads. A task reading a subset of the manifests reads exactly the matching shards, so `added`,
 * `removed` and `modified` come from one consistent view.
 */
internal const val BASELINE_SHARD_FILE_NAME: String = "op-stream-baseline.json"

/**
 * Suffix of the pre-build manifest snapshot, `op-stream-manifest.json`[PREBUILD_MANIFEST_SUFFIX].
 *
 * It lets a session's first save seed the gate baseline
 * ([HotReloadIosTask.seedBaselineFromInstalledBuild]) from the manifest of the build the installed app
 * came from. The reload task runs after its own compile, when the manifest already describes the edit,
 * so the snapshot is taken before that compile (by the IDE, or by [writeIosPreBuildManifestSnapshot]),
 * mtime preserved. Without a snapshot the live manifest is used whenever it predates the install.
 *
 * Two clocks: the snapshot's own mtime is when it was written, and the [PREBUILD_STAMP_SUFFIX] file
 * holds the mtime of the manifest it copied. [iosBaselineSeedSource] requires
 * `sourceMillis <= installedAt <= writtenMillis`:
 *  - `sourceMillis <= installedAt`: the compile it describes preceded the link of the installed image;
 *  - `installedAt <= writtenMillis`: it was taken after that install, so no compile happened between
 *    the install and the snapshot, and the snapshot is the build the app runs.
 * The second bound refuses a snapshot that survived a rebuild and reinstall. Deleting snapshots after
 * use is hygiene, not correctness.
 */
internal const val PREBUILD_MANIFEST_SUFFIX: String = ".prebuild"

/**
 * Suffix of the installed-build copy (`<manifest>.installed`): a manifest an earlier seed proved
 * describes the installed image, with that install's link time in `<copy>`[PREBUILD_STAMP_SUFFIX]. The
 * live manifest stops proving it at the session's first compile and the snapshot is single-use, so
 * without this a relaunch (which brings back the installed build) could only be answered by a full leg.
 */
internal const val INSTALLED_BUILD_SUFFIX: String = ".installed"

/**
 * Suffix of the pre-build snapshot's source-mtime stamp: one decimal number, the `lastModified()` of the
 * manifest the IDE copied. A separate file because the copy's own mtime carries the other clock (when it
 * was taken); see [PREBUILD_MANIFEST_SUFFIX]. Absent or unparseable means the snapshot is refused.
 */
internal const val PREBUILD_STAMP_SUFFIX: String = ".stamp"

/**
 * Whether this invocation should take a pre-build manifest snapshot, i.e. a hot reload is among the
 * requested tasks.
 *
 * Only a reload invocation may take one: a snapshot is useful only when its source predates the
 * installed image's link, so only the first compile after the install (the reload's own) can produce
 * one. A plain `build` would leave a snapshot of the previous build, refused by the clocks but blocking
 * the useful one ([writeIosPreBuildManifestSnapshot] never replaces). An unrecognised request takes
 * none.
 *
 * Suffix-matched like [iosDeltaAutoDerivationRequested] (the IDE passes a full path, a terminal user may
 * not), and only trimmed: `:app:ui-components:hotswanReload…` must not be truncated at the hyphen. Every
 * leg's name counts, since each one's compile overwrites the manifest. Reading
 * `startParameter.taskNames` during configuration is free; the requested tasks are part of the
 * configuration-cache key.
 */
internal fun iosPreBuildSnapshotRequested(
  requestedTaskNames: List<String>,
  vararg reloadTaskNames: String,
): Boolean = requestedTaskNames.any { requested ->
  val name = requested.trim()
  reloadTaskNames.any { name == it || name.endsWith(":$it") }
}

/**
 * Puts the pre-build snapshot action on [compile] in every invocation and lets [requested] decide when
 * it runs. A task's actions are part of its up-to-date check and build cache key, so attaching it only
 * for reloads would flip each module's compile between two keys across a reload and an Xcode build, and
 * every flip would restore or re-run that compile (a klib rewritten under the app).
 */
internal fun attachIosPreBuildManifestSnapshot(compile: Task, requested: Boolean, manifestPath: String) {
  compile.doFirst(IOS_PRE_BUILD_SNAPSHOT_ACTION) {
    if (requested) writeIosPreBuildManifestSnapshot(File(manifestPath))
  }
}

internal const val IOS_PRE_BUILD_SNAPSHOT_ACTION: String = "hotswan: snapshot the pre-build op-stream manifest"

/**
 * Takes the pre-build snapshot of [manifest], with the same protocol as the IDE's
 * `IosPhase1PreGate.writePreBuildManifestSnapshot`, so one reader ([iosBaselineSeedSource]) serves both.
 *
 * The edited module's live manifest was just overwritten by this reload's compile, so the snapshot is
 * its only seed candidate; without this, a terminal user's first save could never seed. Called from a
 * `doFirst` on the iOS simulator `main` compile, so it runs exactly when the manifest is about to be
 * overwritten; an up-to-date compile leaves the live manifest, which candidate 1 covers.
 *
 * Never replaces: a snapshot already on disk is closer to the installed build (a second compile in one
 * invocation would overwrite the good witness). The task cleans up the leftover once it has no job.
 * Total: any failure returns `false`, which costs a full leg.
 */
internal fun writeIosPreBuildManifestSnapshot(manifest: File): Boolean = runCatching {
  val snapshot = File(manifest.parentFile, manifest.name + PREBUILD_MANIFEST_SUFFIX)
  val stamp = File(snapshot.parentFile, snapshot.name + PREBUILD_STAMP_SUFFIX)
  if (snapshot.isFile && stamp.isFile) return true
  if (!manifest.isFile) return false
  val sourceMillis = manifest.lastModified().takeIf { it > 0L } ?: return false
  val temp = File(snapshot.parentFile, snapshot.name + ".tmp")
  // The stamp is removed first: while the copy is replaced, a stamp describing the previous copy must
  // never be readable, because the pair is what the admission test reads.
  stamp.delete()
  temp.writeBytes(manifest.readBytes())
  snapshot.delete()
  if (!temp.renameTo(snapshot)) {
    temp.delete()
    return false
  }
  stamp.writeText(sourceMillis.toString())
  true
}.getOrElse { false }

/**
 * [iosBaselineSeedSource]'s candidate 3: the copy of an earlier seed's source, admitted only while the
 * install it was proven against is still the one the simulator runs (its stamp equals
 * [installedAtMillis]). A relaunch changes which build runs, never which is installed.
 * `-Dhotswan.test.iosInstalledBuildCopy=false` turns it off.
 */
internal fun iosInstalledBuildCopy(manifest: File, installedAtMillis: Long): File? {
  if (installedAtMillis <= 0L || !iosInstalledBuildCopyEnabled()) return null
  val copy = File(manifest.parentFile, manifest.name + INSTALLED_BUILD_SUFFIX)
  val recorded = File(copy.parentFile, copy.name + PREBUILD_STAMP_SUFFIX)
    .takeIf { it.isFile }
    ?.let { runCatching { it.readText().trim().toLong() }.getOrNull() }
    ?: return null
  return copy.takeIf { it.isFile && recorded == installedAtMillis }
}

/**
 * Keeps what a seed just proved for the life of this install: [source] described the image installed at
 * [installedAtMillis], so its copy can re-seed the gate after a relaunch ([iosInstalledBuildCopy]). The
 * stamp is removed before the copy is replaced and written after it. Best-effort: failure costs a
 * relaunch its re-seed (a full leg), never a wrong seed.
 */
internal fun keepIosInstalledBuildManifest(manifest: File, source: File, installedAtMillis: Long) {
  runCatching {
    val copy = File(manifest.parentFile, manifest.name + INSTALLED_BUILD_SUFFIX)
    if (source.canonicalFile == copy.canonicalFile) return
    val stamp = File(copy.parentFile, copy.name + PREBUILD_STAMP_SUFFIX)
    stamp.delete()
    atomicWriteText(copy, source.readText())
    stamp.writeText(installedAtMillis.toString())
  }
}

/** [keepIosInstalledBuildManifest] for whichever candidate proves [manifest]'s installed build now, if any does. */
internal fun keepIosInstalledBuildManifestIfProven(manifest: File, installedAtMillis: Long) {
  iosBaselineSeedSource(manifest, installedAtMillis)?.let { keepIosInstalledBuildManifest(manifest, it, installedAtMillis) }
}

internal fun iosInstalledBuildCopyEnabled(): Boolean = System.getProperty("hotswan.test.iosInstalledBuildCopy") != "false"

/**
 * Where a full-reload-promoted delta base runs: the container's Documents (whose marker mtime is the
 * launch, [iosContainerLaunchStamp]), the launch that loaded it, and the installed app's Mach-O (whose
 * mtime is the install's link time). Written beside `.fullbaseline` by a full reload's promote and
 * cleared by a seed's, whose base is the installed build and true in every launch. Read by
 * [iosRelaunchDeltaBaseOrNull] before the compile.
 */
internal data class FullBaselineOrigin(val documentsPath: String, val launchStamp: Long, val installedImagePath: String)

/** `op-stream-manifest.json.fullbaseline.origin` beside [liveManifest]. */
internal fun iosFullBaselineOriginFile(liveManifest: File): File =
  File(liveManifest.parentFile, liveManifest.name + FULL_BASELINE_MANIFEST_SUFFIX + FULL_BASELINE_ORIGIN_SUFFIX)

internal const val FULL_BASELINE_ORIGIN_SUFFIX: String = ".origin"

/** One tab-separated line. */
internal fun formatFullBaselineOrigin(origin: FullBaselineOrigin): String =
  "${origin.documentsPath}\t${origin.launchStamp}\t${origin.installedImagePath}"

/** The record, or null for anything that is not exactly one well-formed line. */
internal fun parseFullBaselineOrigin(text: String?): FullBaselineOrigin? {
  val fields = text?.trim()?.split('\t') ?: return null
  if (fields.size != 3 || fields.any { it.isBlank() }) return null
  val launch = fields[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
  return FullBaselineOrigin(fields[0], launch, fields[2])
}

/**
 * Suffix of the Xcode-build capture (`<manifest>.xcode`): the manifest as it stood when an Xcode
 * simulator build embedded the framework, stamped in `<copy>`[PREBUILD_STAMP_SUFFIX] with that moment.
 * Written by `embedAndSignAppleFrameworkForXcode` ([captureIosXcodeBuildManifests]), read as
 * [iosBaselineSeedSource]'s fourth candidate ([iosXcodeBuildCapture]).
 */
internal const val XCODE_BUILD_SUFFIX: String = ".xcode"

/**
 * Keeps what this Xcode build links, for every manifest in [manifestPaths]; returns how many were kept.
 *
 * Simulator builds only ([platformName], Xcode's `PLATFORM_NAME`): a device build would replace the
 * capture with one no simulator runs. The embed runs just before Xcode links the app, so the stamp is
 * older than the installed binary; a build that fails before installing leaves a capture newer than the
 * install, which [iosXcodeBuildCapture] refuses. Best-effort: never fails an Xcode build.
 */
internal fun captureIosXcodeBuildManifests(
  manifestPaths: List<String>,
  platformName: String?,
  nowMillis: Long = System.currentTimeMillis(),
): Int {
  if (platformName != "iphonesimulator") return 0
  return manifestPaths.count { captureIosXcodeBuildManifest(File(it), nowMillis) }
}

/** One manifest's capture: the stamp is removed before the copy is replaced and written after. */
internal fun captureIosXcodeBuildManifest(manifest: File, nowMillis: Long): Boolean = runCatching {
  if (!manifest.isFile) return false
  val copy = File(manifest.parentFile, manifest.name + XCODE_BUILD_SUFFIX)
  val stamp = File(copy.parentFile, copy.name + PREBUILD_STAMP_SUFFIX)
  stamp.delete()
  atomicWriteText(copy, manifest.readText())
  stamp.writeText(nowMillis.toString())
  true
}.getOrElse { false }

/**
 * [iosBaselineSeedSource]'s candidate 4: the last Xcode build's capture, admitted only when that build
 * is no newer than the install (its stamp is at or before [installedAtMillis]). Every Xcode simulator
 * build replaces it, so the newest capture at or before the install is the installed build.
 * `-Dhotswan.test.iosXcodeBuildCapture=false` turns it off.
 */
internal fun iosXcodeBuildCapture(manifest: File, installedAtMillis: Long): File? {
  if (installedAtMillis <= 0L || System.getProperty("hotswan.test.iosXcodeBuildCapture") == "false") return null
  val copy = File(manifest.parentFile, manifest.name + XCODE_BUILD_SUFFIX)
  val recorded = File(copy.parentFile, copy.name + PREBUILD_STAMP_SUFFIX)
    .takeIf { it.isFile }
    ?.let { runCatching { it.readText().trim().toLong() }.getOrNull() }
    ?: return null
  return copy.takeIf { it.isFile && recorded in 1L..installedAtMillis }
}

/**
 * Drops a snapshot that can no longer have a job; called when every shard is already seeded. Otherwise
 * a snapshot written by a later save would survive the next rebuild and reinstall, be correctly
 * refused, and still block the good snapshot the next first save would take
 * ([writeIosPreBuildManifestSnapshot] never replaces).
 */
internal fun dropIosPreBuildManifestSnapshot(manifest: File) {
  runCatching {
    val snapshot = File(manifest.parentFile, manifest.name + PREBUILD_MANIFEST_SUFFIX)
    File(snapshot.parentFile, snapshot.name + PREBUILD_STAMP_SUFFIX).delete()
    snapshot.delete()
  }
}

/**
 * The manifest that may seed [manifest]'s baseline shard, or `null` to refuse.
 *
 * [installedAtMillis] is the mtime of the installed app's Mach-O ([iosAppBundleImage]): when the image
 * the simulator runs was linked. Not the `.app` directory's mtime, which `simctl install` moves forward
 * even for a bundle that was not rebuilt, while preserving the inner files' mtimes.
 *
 * Candidates, in order:
 *  1. the live manifest, when it predates the install (no compile since): the ordinary case for every
 *     module this reload did not recompile;
 *  2. the pre-build snapshot, under both of its clocks (see [PREBUILD_MANIFEST_SUFFIX]);
 *  3. the copy an earlier seed kept for this install ([iosInstalledBuildCopy]);
 *  4. the capture of the Xcode build that installed it ([iosXcodeBuildCapture]).
 * Otherwise `null`: a manifest newer than the install describes output the installed image lacks.
 * Refusing costs one full leg; guessing costs a green over a stale screen.
 *
 * A non-positive [installedAtMillis] or a file whose mtime reads as 0 refuses: an unreadable clock is
 * not evidence.
 */
internal fun iosBaselineSeedSource(manifest: File, installedAtMillis: Long): File? {
  if (installedAtMillis <= 0L) return null
  // 1. The live manifest, when no compile has happened since the install: it then describes the
  //    installed image exactly.
  if (manifest.isFile && manifest.lastModified() in 1L..installedAtMillis) return manifest
  // 2. Else the snapshot, under both bounds; 3. else the copy an earlier seed kept for this install;
  // 4. else what the Xcode build that installed it linked.
  return iosPreBuildSnapshotSource(manifest, installedAtMillis)
    ?: iosInstalledBuildCopy(manifest, installedAtMillis)
    ?: iosXcodeBuildCapture(manifest, installedAtMillis)
}

/** [iosBaselineSeedSource]'s candidate 2: the pre-build snapshot, under both bounds (see [PREBUILD_MANIFEST_SUFFIX]). */
private fun iosPreBuildSnapshotSource(manifest: File, installedAtMillis: Long): File? {
  val snapshot = File(manifest.parentFile, manifest.name + PREBUILD_MANIFEST_SUFFIX)
  if (!snapshot.isFile) return null
  val sourceMillis = File(snapshot.parentFile, snapshot.name + PREBUILD_STAMP_SUFFIX)
    .takeIf { it.isFile }
    ?.let { runCatching { it.readText().trim().toLong() }.getOrNull() }
    ?: return null
  val writtenMillis = snapshot.lastModified()
  return snapshot.takeIf { sourceMillis in 1L..installedAtMillis && writtenMillis >= installedAtMillis }
}

/**
 * Why [iosBaselineSeedSource] found nothing, in the user's words, or `null` when it found something. A
 * seed that does not fire costs the session's first structural save a full leg, so the refusal must say
 * which clock failed and what restores it: a missing install stamp, a manifest newer than the install,
 * or a snapshot older than a reinstall each have a different remedy.
 *
 * A sibling rather than a richer return type, so [iosBaselineSeedSource]'s frozen tests keep their
 * oracle. The two must agree: `iosBaselineSeedSource(m, t) == null` iff
 * `iosBaselineSeedRefusal(m, t) != null`, asserted over every fixture in `IosBaselineSeedRefusalTest`.
 */
internal fun iosBaselineSeedRefusal(manifest: File, installedAtMillis: Long): String? {
  if (installedAtMillis <= 0L) {
    return "instant-reload baseline NOT seeded: could not read when this simulator's app image was " +
      "installed, so nothing could be proven to predate it. The first structural save therefore pays a " +
      "full reload to build its baseline. Reinstalling the app from Xcode restores the stamp."
  }
  if (manifest.isFile && manifest.lastModified() in 1L..installedAtMillis) return null
  // Candidates 3 and 4 admit whatever candidate 2 says, so they are asked first; the reasons below are all
  // candidate 2's.
  if (iosInstalledBuildCopy(manifest, installedAtMillis) != null) return null
  if (iosXcodeBuildCapture(manifest, installedAtMillis) != null) return null
  val snapshot = File(manifest.parentFile, manifest.name + PREBUILD_MANIFEST_SUFFIX)
  if (!snapshot.isFile) {
    return "instant-reload baseline NOT seeded for ${manifest.parentFile?.name}: the live manifest was " +
      "written AFTER this app image was installed (a build happened since the install), and no pre-build " +
      "snapshot was on disk to fall back to. The first structural save pays a full reload to build its " +
      "baseline; the next session's pre-warm takes a snapshot and this stops recurring."
  }
  val sourceMillis = File(snapshot.parentFile, snapshot.name + PREBUILD_STAMP_SUFFIX)
    .takeIf { it.isFile }
    ?.let { runCatching { it.readText().trim().toLong() }.getOrNull() }
    ?: return "instant-reload baseline NOT seeded for ${manifest.parentFile?.name}: a pre-build snapshot " +
      "exists but its stamp file is missing or unreadable, and without the source manifest's own mtime " +
      "the snapshot cannot be proven to predate the install. It is refused rather than trusted."
  if (sourceMillis !in 1L..installedAtMillis) {
    return "instant-reload baseline NOT seeded for ${manifest.parentFile?.name}: the snapshot describes a " +
      "compile at $sourceMillis, which is NEWER than this app image's install at $installedAtMillis — it " +
      "describes an edit the running app was never built with, so seeding from it would report an " +
      "un-shipped change as already installed. Rebuild and reinstall the app to realign the two."
  }
  if (snapshot.lastModified() < installedAtMillis) {
    return "instant-reload baseline NOT seeded for ${manifest.parentFile?.name}: the snapshot was taken " +
      "at ${snapshot.lastModified()}, BEFORE this app image was installed at $installedAtMillis, so the " +
      "app has been reinstalled since and the snapshot no longer witnesses what is running. The next " +
      "session's pre-warm replaces it."
  }
  return null
}

/**
 * When the app process answering this container started, or `0` when neither witness exists.
 *
 * Not [iosContainerLaunchStamp], whose rule is that the marker moves on a relaunch and nothing else.
 * This answers "is the running process at least as new as the build on disk?", for which either startup
 * file is a lower bound, so it takes the later of the two (an app has exactly one):
 *  - `Documents/`[HOTSWAN_CONTAINER_MARKER_NAME], written by the hosting container's `viewDidLoad`
 *    (the manually wired Swift shape);
 *  - `Documents/`[HOTSWAN_PORT_FILE_NAME], written by `HotSwanReloadServer.ensureStarted`'s
 *    `onPortBound` (the auto-injected root, which has no container marker).
 * Both move forward on a launch and never back; a file left by a dead process keeps its old mtime, the
 * safe side for [iosSeedLaunchRefusalOrNull]. `0` means "no witness", never "old".
 */
internal fun iosAppLaunchStamp(documents: File): Long {
  fun stamp(name: String): Long = File(documents, name)
    .takeIf { it.isFile }
    ?.let { runCatching { it.lastModified() }.getOrNull() }
    ?.takeIf { it > 0L }
    ?: 0L
  return maxOf(stamp(HOTSWAN_CONTAINER_MARKER_NAME), stamp(HOTSWAN_PORT_FILE_NAME))
}

/**
 * The seed's other admission: the build it describes must be the one the app is running, not merely
 * the one installed. Returns the refusal sentence, or `null` to let the seed stand.
 *
 * [iosBaselineSeedSource] compares files on disk only, and `simctl install` does not relaunch, so an app
 * launched from build N with N+1 installed underneath would seed the gate with N+1's fingerprints. Every
 * declaration that moved between them would then match the baseline and never be pushed, and a fast leg
 * never advances the shard: a permanent silent stale. [iosSessionInstallsOrNull] demands device
 * witnesses before letting a reload carry less; this is the same bar for the seed, at its cheapest
 * witness.
 *
 * A launch stamp of `0` (no startup file: an app that never ran under this runtime) abstains rather
 * than refuses, since refusing would disable seeding for a shape that can never produce the witness. It
 * must never be read as "old".
 */
internal fun iosSeedLaunchRefusalOrNull(launchStamp: Long, installedAtMillis: Long): String? {
  if (launchStamp <= 0L || installedAtMillis <= 0L) return null
  if (launchStamp >= installedAtMillis) return null
  return "not seeding the instant-reload baseline from the INSTALLED build: this simulator has a newer " +
    "build installed (linked at $installedAtMillis) than the app process it is running (started at " +
    "$launchStamp), so the running code is not what that build contains. Seeding from it would record " +
    "edits the app never loaded as already shipped, and a fast leg never re-checks them. Relaunch the " +
    "app to pick the installed build up; this reload takes the full leg, which applies every change"
}

/**
 * The Mach-O inside an installed `.app` bundle (`<X>.app/<X>`, Xcode's default `EXECUTABLE_NAME` =
 * `PRODUCT_NAME` layout), or `null` when the bundle is not a `.app` or holds no such file. `null`
 * refuses rather than falling back to the bundle directory, whose mtime moves on a re-install that
 * rebuilt nothing; an app with a differently named executable keeps the full leg (slower, never wrong).
 */
internal fun iosAppBundleImage(appBundle: File): File? {
  val name = appBundle.name.removeSuffix(".app").takeIf { it.isNotEmpty() && it != appBundle.name }
    ?: return null
  return File(appBundle, name).takeIf { it.isFile }
}

/**
 * Whether the gate would read no baseline from this shard, i.e. whether it may be seeded. Exactly the
 * two conditions under which `pushOpStreamReloadOverSocket` ignores a shard, using the same helpers so
 * they cannot drift:
 *  1. the shard is absent, blank, or has no `key → fp` rows (only [BASELINE_SIGNATURE_KEY_PREFIX] rows
 *     count as empty);
 *  2. the shard is not trusted for the app currently installed and running on this simulator
 *     ([baselineTrustedForRunningApp]); the gate already drops such a shard.
 * A shard the gate does read is never touched: only a full promote may advance a live baseline.
 */
internal fun iosBaselineShardIsSeedable(
  shardText: String?,
  sidecarText: String?,
  udid: String?,
  containerId: String?,
  /** The shard's `.launch` sidecar and the app's current launch: see [baselineLaunchWitnessed]. */
  launchText: String?,
  currentLaunchStamp: Long,
): Boolean {
  if (shardText.isNullOrBlank()) return true
  val rows = runCatching { EmittedClassFingerprint.parse(shardText) }.getOrDefault(emptyMap())
  if (splitBaselineShard(rows).first.isEmpty()) return true
  return !baselineTrustedForRunningApp(sidecarText, launchText, udid, containerId, baselineShardDigest(shardText), currentLaunchStamp)
}

/**
 * The owning module's directory name for a sidecar under `<module>/build/generated/hotswan-v2/`, for
 * the seed's report. Falls back to the deepest name it can reach; this only labels a note.
 */
internal fun generatedSidecarModuleName(sidecar: File): String {
  var dir: File? = sidecar.parentFile // hotswan-v2
  repeat(3) { dir = dir?.parentFile } // generated → build → <module>
  return dir?.name ?: sidecar.parentFile?.name.orEmpty()
}

/**
 * What the session overlay kept the gate from refusing, for the diagnostic channel. Without it,
 * "allowed because the overlay vouched for every modified declaration" and "allowed because nothing was
 * modified" look the same. Emitted only when the set is non-empty: overlay off prints
 * `sessionoverlay=0` on the stage line, so the three states are already distinguishable. The message
 * does not name the kill switch ([IOS_SESSION_OVERLAY_PROPERTY]); a user should never need it.
 */
internal fun iosSessionWithheldNote(withheld: List<String>): String =
  "the session overlay vouched for ${withheld.size} changed declaration(s) this gate would otherwise " +
    "have refused: ${namedOrSummarised(withheld)}. They are already live on this device from an earlier " +
    "push in THIS app launch, so the fast path did not need to carry them again. Without that record " +
    "this reload would have taken the full leg"

/** The one-line `quiet` note a seeded reload prints. */
internal fun iosBaselineSeedNote(modules: List<String>, installedAtMillis: Long): String =
  "seeded the instant-reload baseline for ${modules.size} module(s) (${modules.joinToString(", ")}) from " +
    "the build this simulator has INSTALLED (its image was linked at $installedAtMillis) — no full reload " +
    "was needed to prepare the fast path"

/**
 * Key prefix under which a baseline shard records a covered declaration's signature digest
 * ([ReloadableDecl.sigFp]) beside its total fingerprint: `@sig:<declKey>`.
 *
 * The same file, not a sidecar: fingerprint and signature are two halves of one statement, and in one
 * file the temp-then-rename and [withBaselineShardLock] write keep them atomic, and an untrusted shard
 * drops both. Collision-free: a key is `<fqName>(<paramTypes>)` or a bare fq-name, and no Kotlin
 * fq-name begins with `@`. An older shard simply has no such rows ("signature unknown", so refuse once
 * and re-seed). Readers must split these rows out of the fingerprint map: left in, each would read as a
 * `removed` declaration and block the fast path forever.
 */
internal const val BASELINE_SIGNATURE_KEY_PREFIX: String = "@sig:"

/**
 * The promotion namespace in a baseline shard: `@promo:<promoted name> → "1"`. The file-local promotion
 * set discriminates a delta that lands from one that crashes the app, and the router can act on it only
 * by diffing against what the device was last given, which is what a baseline shard records.
 */
internal const val BASELINE_PROMOTION_KEY_PREFIX: String = "@promo:"

/**
 * The promotion names the baseline had and this compile no longer does. `null` on either side means
 * unknown (an older shard, or a compile that predates [PROMOTION_SET_FILE_NAME]), and unknown loses
 * nothing: treating it as a total loss would refuse every delta on the first build after an upgrade.
 */
internal fun promotionLostSince(baseline: Set<String>?, current: Set<String>?): Set<String> {
  if (baseline == null || current == null) return emptySet()
  return baseline - current
}

/** The adapter exclusion sidecar's file name, a sibling of `op-stream-manifest.json`. */
internal const val ADAPTER_EXCLUSIONS_FILE_NAME: String = "op-stream-adapter-exclusions.json"

/** The one exclusion reason known to make a shape edit fatal under a delta (see [iosDeltaRouteFor]). */
internal const val EARLY_RETURN_GROUP_EXIT_REASON: String = "EARLY_RETURN_GROUP_EXIT"

/**
 * The declarations that call a composable excluded for [EARLY_RETURN_GROUP_EXIT]. Filtered by reason
 * on purpose: shape edits above `NON_UNIT_RETURN` and `ARITY_UNSUPPORTED` callees land correctly, so
 * every exclusion's callers would refuse working cells.
 *
 * A naive scrape, like the readers beside it: the schema is flat, and a parser dependency here would be
 * a new failure mode. A sidecar without `callers` yields nothing, read as "no edge known".
 */
internal fun parseEarlyReturnCallers(json: String): Set<String> {
  val out = LinkedHashSet<String>()
  for (block in json.substringAfter("\"excluded\"", "").split("{")) {
    if (!block.contains("\"$EARLY_RETURN_GROUP_EXIT_REASON\"")) continue
    val callers = block.substringAfter("\"callers\"", "").substringAfter('[', "").substringBefore(']')
    Regex("\"([^\"]+)\"").findAll(callers).forEach { out += it.groupValues[1] }
  }
  return out
}

/** The promotion sidecar's file name, a sibling of `op-stream-manifest.json` written by the same compile. */
internal const val PROMOTION_SET_FILE_NAME: String = "op-stream-promotion-set.json"

/**
 * The `promoted` names from [PROMOTION_SET_FILE_NAME]'s JSON, by naive scrape like the adapter-subjects
 * reader (flat schema, runs on every promote). A refused promotion (`"refused": true`) yields an empty
 * list, so the router sees "no promotion set" rather than "the set is empty".
 */
internal fun parsePromotionSet(json: String): List<String> {
  if (Regex(""""refused"\s*:\s*true""").containsMatchIn(json)) return emptyList()
  val body = json.substringAfter(""""promoted"""", "").substringAfter('[', "").substringBefore(']')
  return Regex(""""([^"]+)"""").findAll(body).map { it.groupValues[1] }.toList()
}

/**
 * Splits a parsed baseline shard into `declKey → fp` fingerprints, `declKey → sigFp` signatures (the
 * [BASELINE_SIGNATURE_KEY_PREFIX] rows) and promotion rows, prefixes stripped. A shard without signature
 * rows refuses every modified covered declaration until the next full delivery re-seeds it: the safe,
 * self-healing direction.
 */
internal fun splitBaselineShard(
  rows: Map<String, String>,
): Triple<Map<String, String>, Map<String, String>, Map<String, String>> {
  val fingerprints = LinkedHashMap<String, String>()
  val signatures = LinkedHashMap<String, String>()
  val promotion = LinkedHashMap<String, String>()
  for ((key, value) in rows) {
    when {
      key.startsWith(BASELINE_SIGNATURE_KEY_PREFIX) ->
        signatures[key.removePrefix(BASELINE_SIGNATURE_KEY_PREFIX)] = value
      key.startsWith(BASELINE_PROMOTION_KEY_PREFIX) ->
        promotion[key.removePrefix(BASELINE_PROMOTION_KEY_PREFIX)] = value
      // An unrecognised namespace is dropped, never filed as a fingerprint: a key the manifest cannot
      // contain would be a permanent `removed` and block the fast path on any host that predates the
      // namespace. Matched as `@<name>:` rather than a bare `@`, so a declaration that somehow begins
      // with `@` stays a fingerprint.
      BASELINE_NAMESPACE_ROW.containsMatchIn(key) -> Unit
      else -> fingerprints[key] = value
    }
  }
  return Triple(fingerprints, signatures, promotion)
}

/**
 * Namespace of a baseline row naming a shared key's copies: `@copies:<key> → fp,fp,…`, sorted, written
 * only for a key that two or more declarations of one module share. An older reader drops the
 * namespace ([splitBaselineShard]).
 */
internal const val BASELINE_COPIES_KEY_PREFIX: String = "@copies:"

/** The [BASELINE_COPIES_KEY_PREFIX] rows of a parsed shard: `key → its copies' fingerprints`. */
internal fun baselineCopies(rows: Map<String, String>): Map<String, List<String>> =
  rows.entries
    .filter { it.key.startsWith(BASELINE_COPIES_KEY_PREFIX) }
    .associate { (key, value) -> key.removePrefix(BASELINE_COPIES_KEY_PREFIX) to value.split(',').filter(String::isNotEmpty) }

/**
 * The shared keys whose copies changed: a copy's fingerprint left and another arrived.
 *
 * A key carries no file, so two `private` top-level declarations with one name in one package share
 * it, and the manifest lists a row for each. The gate folds rows by key (last wins), which would hide an
 * edit to an earlier copy, so shared keys are compared as multisets. Pure growth or shrinkage is not a
 * change: a copy added or removed in one file leaves the others as they were, and the delta's carry
 * handles it.
 *
 * The baseline side is the key's [BASELINE_COPIES_KEY_PREFIX] row, or its single fingerprint, so a
 * shard written before those rows existed compares as before until the next promote.
 */
internal fun sharedKeyCopyChanges(
  current: List<ReloadableDecl>,
  baseline: Map<String, String>,
  baselineCopies: Map<String, List<String>>,
): Set<String> {
  val now = current.groupBy({ it.key }, { it.fp })
  val shared = now.filterValues { it.size > 1 }.keys + baselineCopies.keys
  return shared.filterTo(LinkedHashSet()) { key ->
    val before = baselineCopies[key] ?: listOfNotNull(baseline[key])
    val after = now[key].orEmpty()
    before.isNotEmpty() && multisetMinus(before, after).isNotEmpty() && multisetMinus(after, before).isNotEmpty()
  }
}

/** [a] without one occurrence of each element of [b]: `[x, x] - [x]` is `[x]`, not `[]` as `List.minus` has it. */
private fun multisetMinus(a: List<String>, b: List<String>): List<String> {
  val left = b.groupingBy { it }.eachCount().toMutableMap()
  return a.filter { x ->
    val n = left[x] ?: 0
    if (n > 0) left[x] = n - 1
    n == 0
  }
}

/**
 * Namespace of a baseline row naming what referenced a file-private declaration when the baseline was
 * taken: `@callers:<key> → ["<row key>", …]` (JSON, sorted), for every row the manifest marks with
 * [ReloadableDecl.callers]. A removed declaration is admitted only through this row ([admittedPrivate]),
 * so one missing from an older shard stays offending until the next promote.
 */
internal const val BASELINE_CALLERS_KEY_PREFIX: String = "@callers:"

/** The [BASELINE_CALLERS_KEY_PREFIX] rows of a parsed shard: `key → the rows that referenced it`. A malformed row is dropped. */
internal fun baselineCallers(rows: Map<String, String>): Map<String, List<String>> =
  rows.entries
    .filter { it.key.startsWith(BASELINE_CALLERS_KEY_PREFIX) }
    .mapNotNull { (key, value) ->
      val keys = (runCatching { MiniJson.parse(value) }.getOrNull() as? List<*>)?.map { it as? String ?: return@mapNotNull null }
      keys?.let { key.removePrefix(BASELINE_CALLERS_KEY_PREFIX) to it }
    }
    .toMap()

/** A namespaced shard row, `@<name>:<key>`. See [splitBaselineShard]'s `else`. */
private val BASELINE_NAMESPACE_ROW = Regex("""^@[A-Za-z][A-Za-z0-9]*:""")

/**
 * The rows a baseline shard records for [decls]: every declaration's `key → fp`, plus a
 * `@sig:<key> → sigFp` row for each covered declaration whose manifest supplied one.
 */
internal fun baselineShardRows(
  decls: List<ReloadableDecl>,
  promoted: Collection<String> = emptyList(),
): Map<String, String> {
  val rows = LinkedHashMap<String, String>()
  for (decl in decls) rows[decl.key] = decl.fp
  for (decl in decls) decl.sigFp?.let { rows[BASELINE_SIGNATURE_KEY_PREFIX + decl.key] = it }
  // A key two or more declarations share, with every copy's fingerprint; see [sharedKeyCopyChanges].
  for ((key, copies) in decls.groupBy({ it.key }, { it.fp })) {
    if (copies.size > 1) rows[BASELINE_COPIES_KEY_PREFIX + key] = copies.sorted().joinToString(",")
  }
  // What referenced each file-private declaration, for its removal ([admittedPrivate]). A key several
  // rows share is written only when every one of them is file-private.
  for ((key, copies) in decls.groupBy { it.key }) {
    if (copies.any { it.callers == null }) continue
    val callers = copies.flatMapTo(sortedSetOf()) { it.callers.orEmpty() }
    rows[BASELINE_CALLERS_KEY_PREFIX + key] = callers.joinToString(",", "[", "]") { IosResidentMerge.jsonString(it) }
  }
  // The promotion rows ([BASELINE_PROMOTION_KEY_PREFIX]): membership is the whole signal, so the value
  // is a constant. Sorted so two promotes of the same delivery write identical bytes.
  for (name in promoted.toSortedSet()) rows[BASELINE_PROMOTION_KEY_PREFIX + name] = "1"
  return rows
}

/**
 * Whether the baseline shard whose container sidecar reads [sidecarText] still describes what the app
 * on [udid] runs.
 *
 * The sidecar records, per simulator, the app data-container UUID (`…/Application/<UUID>/Documents`)
 * the shard was promoted under (stable across reloads, new on an out-of-band reinstall) and the digest
 * of the shard content that promote wrote ([baselineShardDigest]): `<udid>\t<containerId>\t<digest>`.
 * Keyed by UDID because one value per shard could only be true for one simulator. The digest matters
 * because the shard file is shared: with `-PhotswanIosUdid=<A>,<B>`, simulator A's delivery advances
 * the shard B is gated against next, and a simulator skipped in one run keeps an old matching container
 * record. An equal digest means the shard has not been re-promoted since this simulator's delivery. (A
 * per-UDID shard file would be better, but the IDE's `IosPhase1PreGate` reads `op-stream-baseline.json`
 * by name.)
 *
 * Precedence:
 *  - no sidecar (`null`): trusted (written before sidecars existed; no current writer produces this);
 *  - a record for this [udid]: trusted iff it names both [currentContainerId] and
 *    [currentShardDigest]. A record without a digest is not trusted: it proves an install, not a
 *    content, and trusting it would stop the fast path from ever re-promoting it;
 *  - no record for this udid but a legacy bare line: compare that (the single-value format);
 *  - records exist but none for this udid: not trusted, since this simulator never received this
 *    shard. It costs one warm restart, which writes the record;
 *  - [currentContainerId] unresolvable: trusted (no comparison is possible).
 */
internal fun baselineTrustedForContainer(
  sidecarText: String?,
  udid: String?,
  currentContainerId: String?,
  currentShardDigest: String,
): Boolean {
  if (sidecarText == null || currentContainerId == null) return true
  var legacy: String? = null
  var sawKeyedRecord = false
  for (raw in sidecarText.lineSequence()) {
    val line = raw.trim()
    if (line.isEmpty() || line.startsWith("#")) continue
    val tab = line.indexOf('\t')
    if (tab < 0) {
      if (legacy == null) legacy = line
      continue
    }
    sawKeyedRecord = true
    if (udid != null && line.substring(0, tab) == udid) {
      val value = line.substring(tab + 1)
      val split = value.indexOf('\t')
      // No digest field: names the install this shard was promoted under, but not which promote.
      if (split < 0) return false
      return value.substring(0, split).trim() == currentContainerId &&
        value.substring(split + 1).trim() == currentShardDigest
    }
  }
  legacy?.let { return it == currentContainerId }
  // Keyed records exist, but none names this simulator: it never received this shard.
  return !sawKeyedRecord
}

/**
 * The content identity of a baseline shard: SHA-256 (hex) of the exact bytes [promoteBaselineShard]
 * writes, which is the text the gate re-reads. Content-addressed so writer and reader cannot drift (no
 * clock, sequence or extra file). An absent shard digests as the empty string, which only matches a
 * record written for an empty shard.
 */
internal fun baselineShardDigest(shardText: String?): String =
  java.security.MessageDigest.getInstance("SHA-256")
    .digest(shardText.orEmpty().toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

/**
 * Merges `<udid> → <containerId>\t<shardDigest>` into a container sidecar's [existingText] and returns
 * the new body, sorted so an unchanged set rewrites identical bytes. Legacy bare lines are dropped, so
 * one cannot answer for a simulator without its own record; other simulators' values are copied
 * verbatim.
 */
internal fun mergeContainerRecord(
  existingText: String?,
  udid: String,
  containerId: String,
  shardDigest: String,
): String {
  val records = sortedMapOf<String, String>()
  existingText?.lineSequence()?.forEach { raw ->
    val line = raw.trim()
    if (line.isEmpty() || line.startsWith("#")) return@forEach
    val tab = line.indexOf('\t')
    if (tab > 0) records[line.substring(0, tab)] = line.substring(tab + 1).trim()
  }
  records[udid] = "$containerId\t$shardDigest"
  return records.entries.joinToString(separator = "\n", postfix = "\n") { "${it.key}\t${it.value}" }
}

/**
 * Suffix of the baseline shard's unconsumed-delivery sidecar (`op-stream-baseline.json.unconsumed`),
 * the state behind promote-with-retry ("seed from delivered, retry until consumed"). One UDID per line:
 * the simulators whose last full delivery (the one that promoted this shard) was not proven consumed.
 *
 * The full path's consumption is asynchronous, so its evidence is the container's ack (or, on a
 * pre-ack runtime, the presence marker [HOTSWAN_CONTAINER_MARKER_NAME]). A container-less app still
 * needs the promote, since it is the gate's only seeding point and without it the socket fast path
 * refuses everything. So the promote runs, and this sidecar records the outcome: while a simulator is
 * listed, [pushOpStreamReloadOverSocket] refuses the nothing-changed instant success
 * ([IOS_UNCONSUMED_RETRY_REASON]) so the full task re-delivers; a delivery acked as consumed clears it.
 * A genuinely changed reloadable edit is never blocked.
 *
 * Per shard (like `.container`), so a dependency module's own reload task sees the entry delivery's
 * outcome, and per UDID, so one container-less simulator never forces a sibling into warm restarts.
 */
internal const val BASELINE_UNCONSUMED_SUFFIX: String = ".unconsumed"

/**
 * Suffix of the baseline shard's app-container sidecar (`<shard>.container`); see
 * [baselineTrustedForContainer] and [mergeContainerRecord]. One constant for writer and reader.
 */
internal const val BASELINE_CONTAINER_SUFFIX: String = ".container"

/**
 * Suffix of the baseline shard's launch sidecar (`<shard>.launch`): per simulator, which app launch the
 * shard's promote delivered into. See [baselineLaunchWitnessed] and [mergeLaunchRecord].
 *
 * A separate file rather than a third field of the `.container` record: the IDE mirrors that record's
 * parse (`IosPhase1PreGate.iosBaselineProvablyUntrusted` reads everything after the first tab as the
 * digest), so an IDE plugin one release behind would read a new field as a different digest and skip
 * every fast leg. The two plugins ship separately.
 */
internal const val BASELINE_LAUNCH_SUFFIX: String = ".launch"

/**
 * The `route=` token of a zero-update proven to be nothing to do
 * ([OpStreamPushResult.Applied.noOpProven]). A wire word: the IDE's `IOS_ROUTE_NOOP` must spell it the
 * same.
 */
internal const val IOS_ROUTE_NOOP: String = "noop"

/** What [mergeLaunchRecord] records for a promote that delivered nothing: a seed from the installed build. */
internal const val NO_LAUNCH: String = "-"

/**
 * Merges `<udid> → <shardDigest>\t<launch>` into a launch sidecar's [existingText]. [launchStamp] is the
 * launch that loaded the promote's delivery ([iosContainerLaunchStamp], `0` when the app has no
 * container marker); null records [NO_LAUNCH]. Per simulator and deterministic, like
 * [mergeContainerRecord].
 */
internal fun mergeLaunchRecord(
  existingText: String?,
  udid: String,
  shardDigest: String,
  launchStamp: Long?,
): String {
  val records = sortedMapOf<String, String>()
  existingText?.lineSequence()?.forEach { raw ->
    val line = raw.trim()
    if (line.isEmpty() || line.startsWith("#")) return@forEach
    val tab = line.indexOf('\t')
    if (tab > 0) records[line.substring(0, tab)] = line.substring(tab + 1).trim()
  }
  records[udid] = "$shardDigest\t${launchStamp?.coerceAtLeast(0L) ?: NO_LAUNCH}"
  return records.entries.joinToString(separator = "\n", postfix = "\n") { "${it.key}\t${it.value}" }
}

/**
 * Everything the gate asks before diffing against a shard: that this simulator received exactly this
 * content ([baselineTrustedForContainer]) and, when that answer came from this simulator's own keyed
 * record, that the app is still in the launch the record's promote delivered into
 * ([baselineLaunchWitnessed]). The legacy shapes (no sidecar, a bare single-simulator line) name no
 * promote and keep the trust they had. One predicate for the gate and the seed, so they cannot
 * disagree about which shard the app runs.
 */
internal fun baselineTrustedForRunningApp(
  sidecarText: String?,
  launchText: String?,
  udid: String?,
  currentContainerId: String?,
  currentShardDigest: String,
  currentLaunchStamp: Long,
): Boolean {
  if (!baselineTrustedForContainer(sidecarText, udid, currentContainerId, currentShardDigest)) return false
  if (udid == null || !hasKeyedRecordFor(sidecarText, udid)) return true
  return baselineLaunchWitnessed(launchText, udid, currentShardDigest, currentLaunchStamp)
}

private fun hasKeyedRecordFor(sidecarText: String?, udid: String): Boolean =
  sidecarText.orEmpty().lineSequence().any { raw ->
    val line = raw.trim()
    val tab = line.indexOf('\t')
    !line.startsWith("#") && tab > 0 && line.substring(0, tab) == udid
  }

/**
 * Whether the app is still in the launch this shard's promote delivered into.
 *
 * A cold launch purges every delivery (`HotSwanColdLaunch`) and the app runs the installed build again,
 * so a shard a full reload promoted is true only within the launch that loaded it. Without this, after
 * a relaunch the gate would diff the next save against that shard, push only what moved since, and
 * report success over the declarations the relaunch reverted. A seeded shard ([NO_LAUNCH]) describes
 * the installed build, which no launch moves.
 *
 * The launch is the container marker's mtime ([iosContainerLaunchStamp]): the cold-launch reset
 * deletes it and the container recreates it, while a warm restart does not, so it moves on a relaunch
 * and nothing else. Not the delivered framework's presence: the container deletes every delivery right
 * after loading it (`hotSwanReclaimDelivery`). With no marker at either end (`0` = `0`) the witness
 * abstains.
 *
 * Dropped (costing one full leg that writes the record) when there is no record for this simulator, a
 * record for other content, or another launch. No [udid] changes nothing. On by default;
 * `-Dhotswan.test.iosBaselineLaunchWitness=false` turns it off ([iosBaselineLaunchWitnessEnabled]).
 */
internal fun baselineLaunchWitnessed(
  launchText: String?,
  udid: String?,
  shardDigest: String,
  currentLaunchStamp: Long,
): Boolean {
  if (!iosBaselineLaunchWitnessEnabled() || udid == null) return true
  return launchRecordProves(launchText, udid, shardDigest, currentLaunchStamp)
}

/**
 * Whether this simulator's launch record proves the app runs what the shard describes: a seed
 * ([NO_LAUNCH]) describes the installed build every launch starts from; a full reload's record proves
 * it only within that launch. What [baselineLaunchWitnessed] gates on when enabled, and what a
 * zero-update needs before it may call itself a no-op either way.
 */
internal fun launchRecordProves(launchText: String?, udid: String, shardDigest: String, currentLaunchStamp: Long): Boolean {
  val value = launchRecordFor(launchText, udid) ?: return false
  val tab = value.indexOf('\t')
  if (tab < 0 || value.substring(0, tab).trim() != shardDigest) return false
  val launch = value.substring(tab + 1).trim()
  return launch == NO_LAUNCH || launch.toLongOrNull() == currentLaunchStamp
}

/**
 * Whether the shard's record failed only because the app launched since (rather than an older promote
 * or a sibling's content): the case worth one line, since it explains a full leg nobody asked for.
 */
internal fun launchedSinceRecord(launchText: String?, udid: String?, shardDigest: String): Boolean {
  val value = udid?.let { launchRecordFor(launchText, it) } ?: return false
  val tab = value.indexOf('\t')
  if (tab < 0 || value.substring(0, tab).trim() != shardDigest) return false
  return value.substring(tab + 1).trim() != NO_LAUNCH
}

/** One line for every module whose baseline a relaunch took from under the gate, or null for none. */
internal fun iosBaselineRelaunchNote(modules: Collection<String>): String? {
  if (modules.isEmpty()) return null
  return "the app was relaunched since the last full reload, so the instant-reload baseline of " +
    "${modules.joinToString()} no longer describes the running app (a relaunch returns it to the installed " +
    "build). This reload takes the full leg, which applies every change"
}

private fun launchRecordFor(launchText: String?, udid: String): String? {
  for (raw in launchText.orEmpty().lineSequence()) {
    val line = raw.trim()
    if (line.isEmpty() || line.startsWith("#")) continue
    val tab = line.indexOf('\t')
    if (tab > 0 && line.substring(0, tab) == udid) return line.substring(tab + 1).trim()
  }
  return null
}

/**
 * Kill switch for the launch witness, on by default: `-Dhotswan.test.iosBaselineLaunchWitness=false`
 * restores trust without the launch check.
 */
internal fun iosBaselineLaunchWitnessEnabled(): Boolean =
  System.getProperty("hotswan.test.iosBaselineLaunchWitness") != "false"

/**
 * Prefix of the per-shard lock file that serialises a baseline promote's read-modify-write
 * ([withBaselineShardLock]). Only its existence and OS lock matter.
 *
 * Not a sibling of the shard: `<module>/build/generated/hotswan-v2/` is checked byte-for-byte by
 * `IosResolvedGraphModuleSetTest`, and a lock file there would be a visible artifact. It lives in the
 * JVM temp dir under a name derived from the shard's absolute path, stable across the separate daemons
 * and invocations it coordinates.
 *
 * Never deleted, deliberately: the name is a pure function of the shard path, so the set grows with the
 * number of distinct module paths, not reloads, and each file is empty. Unlinking one would break the
 * lock: a file lock is held on an inode, so if the file is deleted while another process holds it, the
 * next process locks a fresh inode at the same path. The OS purges `$TMPDIR` on its own schedule.
 */
internal const val BASELINE_SHARD_LOCK_PREFIX: String = "hotswan-baseline-"

/** The (temp-dir) lock file coordinating promotes of [shard]. Stable for a given absolute shard path. */
internal fun baselineShardLockFile(shard: File): File {
  val digest = java.security.MessageDigest.getInstance("SHA-256")
    .digest(shard.absolutePath.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
  return File(System.getProperty("java.io.tmpdir"), "$BASELINE_SHARD_LOCK_PREFIX${digest.take(32)}.lock")
}

/**
 * In-JVM monitors, one per shard path: the intra-daemon half of [withBaselineShardLock]. Gradle runs a
 * `--parallel` build's tasks in one daemon JVM, where two [java.nio.channels.FileLock] acquisitions on
 * the same file from different threads throw `OverlappingFileLockException` instead of blocking. Keyed
 * by absolute path (canonicalising can throw I/O).
 */
private val baselineShardMonitors = java.util.concurrent.ConcurrentHashMap<String, Any>()

/**
 * Runs [block] with exclusive access to [shard] and its sidecars, so a promote's read-modify-write
 * cannot interleave with another promoter's: a delivery promotes every dependency module's shard while
 * that module's own reload task promotes the same file (in parallel under `--parallel`, or across an IDE
 * and a CLI invocation), and an interleaving drops the loser's per-simulator record. Two layers: an
 * in-JVM monitor and an OS file lock on [baselineShardLockFile].
 *
 * If the lock file cannot be created or locked, [block] still runs unsynchronised (refusing would be
 * worse: the promote is the socket fast path's only seeding point), and [note] says so, since a dropped
 * `.unconsumed` record re-enables the `Applied(0)` green. [note] is required so every caller answers
 * that.
 *
 * @param lockFile injectable only so the unsynchronised arm is testable.
 */
internal fun <T> withBaselineShardLock(
  shard: File,
  lockFile: File = baselineShardLockFile(shard),
  note: (String) -> Unit,
  block: () -> T,
): T {
  val monitor = baselineShardMonitors.computeIfAbsent(shard.absolutePath) { Any() }
  return synchronized(monitor) {
    val handle = runCatching { java.io.RandomAccessFile(lockFile, "rw") }
      .getOrElse { failure ->
        note(unsynchronisedBaselinePromoteNote(shard, "${failure.javaClass.simpleName}: ${failure.message}"))
        return@synchronized block()
      }
    handle.use { raf ->
      val lock = runCatching { raf.channel.lock() }
        .getOrElse { failure ->
          note(unsynchronisedBaselinePromoteNote(shard, "${failure.javaClass.simpleName}: ${failure.message}"))
          null
        }
      try {
        block()
      } finally {
        runCatching { lock?.release() }
      }
    }
  }
}

/** The note [withBaselineShardLock] prints when a promote ran unsynchronised; shared by both degrade arms. */
internal fun unsynchronisedBaselinePromoteNote(shard: File, why: String): String =
  "hotswan-ios: promoting ${shard.name} WITHOUT the cross-process lock ($why). The promote still ran; " +
    "what is off is the guard against a concurrent promoter of the same shard (another Gradle " +
    "invocation, or a dependency module's own reload) merging over it. If a later reload reports " +
    "\"reloaded instantly (0 update(s))\" over a screen that did not change, this is the first thing to " +
    "suspect. Your app and this reload are unaffected."

/**
 * Writes [text] to [target] so a concurrent reader or a crash only ever sees the old bytes or the new
 * ones. [java.io.File.writeText] truncates first, and for the baseline sidecars an empty file is wrong
 * (an empty `.unconsumed` reads as "nothing pending"). Temp-then-rename with a temp name unique per
 * process and call (a fixed `.tmp` name would collide between concurrent writers), removed on every
 * exit path. The rename is atomic within a filesystem; the copy fallback covers cross-device targets.
 */
internal fun atomicWriteText(target: File, text: String) {
  target.parentFile?.mkdirs()
  val tmp = File(
    target.parentFile,
    "${target.name}.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}",
  )
  try {
    tmp.writeText(text)
    if (!tmp.renameTo(target)) {
      // Racy or cross-device rename fallback; still ends at the target file.
      tmp.copyTo(target, overwrite = true)
    }
  } finally {
    tmp.delete()
  }
}

/**
 * The `quiet` note for a baseline-promotion failure. [shard] is the shard being written, or `null` for
 * the outer per-delivery wrapper. It says what was lost: a missing shard makes the next reload a full
 * one (merely slow), while a missing `.unconsumed` record could hand a no-change reload a green over a
 * payload nothing loaded. The delivery itself succeeded, so this is a note, not a failure.
 */
internal fun baselinePromotionFailureNote(shard: File?, failure: Throwable): String =
  "could not record this delivery in the instant-reload baseline" +
    (shard?.let { " (${it.path})" } ?: "") +
    ": ${failure.javaClass.simpleName}${failure.message?.let { ": $it" } ?: ""}. The framework WAS " +
    "delivered, so this build is fine; the cost is that the next reload cannot trust the baseline — it " +
    "will do a full reload rather than an instant one, and a delivery this build could not mark as " +
    "unconsumed will not be retried automatically."

/**
 * The reason [pushOpStreamReloadOverSocket] gives when it refuses the nothing-changed instant success
 * because a prior full delivery is still recorded unconsumed ([BASELINE_UNCONSUMED_SUFFIX]). It routes
 * the full task to the framework copy (the re-delivery) and the fast task to the "instant reload
 * unavailable" fall-back. Must stay in lockstep with [unconsumedDeliveryReport]'s retry sentence.
 *
 * It must not name a cause, because its only input is "a record names this simulator": a previous
 * delivery went unconsumed, for any of the reasons [iosDeliveryProof] can decline (no container,
 * `entry-missing`, `entry-threw`, `embed-failed`, a missing ack, a reused base name). That delivery's
 * own report already named the cause; this line points at it.
 */
internal const val IOS_UNCONSUMED_RETRY_REASON: String =
  "previous delivery was never loaded — re-delivering the framework " +
    "(that delivery's own `delivery NOT consumed` line names the cause)"

/**
 * Whether an unconsumed-delivery record ([recordText]) demands a re-delivery for [udid]. A `null`
 * [udid] with any recorded simulator answers `true`: without an identity the safe direction is one extra
 * copy, never an instant success over a payload that was never loaded. An absent or empty record
 * answers `false`.
 */
internal fun deliveryUnconsumedForSim(recordText: String?, udid: String?): Boolean {
  val records = parseUnconsumedRecord(recordText)
  if (records.isEmpty()) return false
  return udid == null || udid in records
}

/**
 * Merges [udid] into an unconsumed-delivery record body after a full delivery that was not proven
 * consumed. Sorted, one UDID per line, trailing newline, so re-recording rewrites identical bytes.
 */
internal fun mergeUnconsumedRecord(existingText: String?, udid: String): String =
  (parseUnconsumedRecord(existingText) + udid).sorted().joinToString(separator = "\n", postfix = "\n")

/**
 * The unconsumed-delivery record with [udid] cleared, after a delivery proven consumed. Returns `null`
 * when no simulator remains, and the caller deletes the sidecar. Other simulators' records survive.
 */
internal fun clearedUnconsumedRecord(existingText: String?, udid: String): String? =
  (parseUnconsumedRecord(existingText) - udid)
    .takeIf { it.isNotEmpty() }
    ?.sorted()
    ?.joinToString(separator = "\n", postfix = "\n")

/** The recorded simulators in an unconsumed-delivery sidecar body: trimmed lines, blanks/`#` skipped. */
private fun parseUnconsumedRecord(text: String?): Set<String> {
  if (text == null) return emptySet()
  return text.lineSequence()
    .map { it.trim() }
    .filter { it.isNotEmpty() && !it.startsWith("#") }
    .toCollection(LinkedHashSet())
}

/**
 * Parses the adapter-subjects sidecar JSON (an array of subject keys). Empty when absent, malformed or
 * not an array of strings: the gate then treats every `covered` composable as not socket-reloadable (so
 * a warm restart), the safe direction. Never throws.
 */
internal fun parseAdapterSubjects(json: String): Set<String> {
  val arr = runCatching { MiniJson.parse(json) }.getOrNull() as? List<*> ?: return emptySet()
  return arr.filterIsInstance<String>().toSet()
}

/**
 * Every registered id in one module's [EXIT_REGISTRY_IDS_FILE_NAME], across all buckets
 * (`{"<registryName>": [id, …], …}`, one bucket per runtime registry). Unioned rather than matched to
 * opcodes: a second contract to keep in sync would risk fabricated divergences, and a union only makes
 * the audit more permissive. Unreadable or malformed yields empty, which callers must read as "cannot
 * audit", not "everything is unregistered".
 */
internal fun parseRegisteredIds(json: String): Set<Int> {
  val root = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return emptySet()
  val out = LinkedHashSet<Int>()
  for (bucket in root.values) {
    (bucket as? List<*>)?.forEach { element -> (element as? Number)?.let { out.add(it.toInt()) } }
  }
  return out
}

/**
 * Parses the manifest's `reloadableDecls[]`. Empty when absent or malformed: the gate then sees an
 * empty `current`, which against an empty baseline passes vacuously. Never throws. `sigFp` is optional;
 * a missing or non-string value is `null`, which [fastReloadGate] treats as unknown, not unchanged.
 */
internal fun parseReloadableDecls(manifestJson: String): List<ReloadableDecl> {
  val root = runCatching { MiniJson.parse(manifestJson) }.getOrNull() as? Map<*, *> ?: return emptyList()
  val arr = root["reloadableDecls"] as? List<*> ?: return emptyList()
  return arr.mapNotNull { raw ->
    val obj = raw as? Map<*, *> ?: return@mapNotNull null
    val key = obj["key"] as? String ?: return@mapNotNull null
    val fp = obj["fp"] as? String ?: return@mapNotNull null
    val covered = obj["covered"] as? Boolean ?: false
    ReloadableDecl(
      key,
      fp,
      covered,
      (obj["sigFp"] as? String)?.takeIf { it.isNotBlank() },
      (obj["source"] as? String)?.takeIf { it.isNotBlank() },
      // A malformed list says nothing, so the declaration is read as not file-private: never admitted.
      (obj["callers"] as? List<*>)?.let { raw -> raw.map { it as? String ?: return@let null } },
      // A malformed list says nothing either; the IDE then falls back to every literal of the file.
      (obj["blindLiterals"] as? List<*>)?.let { raw -> raw.map { it as? String ?: return@let null } },
      (obj["literalReads"] as? List<*>)?.let { raw -> raw.map { it as? String ?: return@let null } },
      (obj["literalOwn"] as? List<*>)?.let { raw -> raw.map { it as? String ?: return@let null } },
      (obj["literalForeign"] as? List<*>)?.let { raw -> raw.map { it as? String ?: return@let null } },
    )
  }
}

//
// Build provenance: is this manifest from the compile that saw the edit?
//
// The gate compares the manifest against a baseline ("did anything change since the last delivery?"),
// which says nothing about whether the manifest is current. When a compile fails to rewrite it, an old
// manifest reads `current == baseline`, and the gate would return an `Applied` with nothing pushed
// (`reloaded … instantly (0 update(s))`) for an edit that was never compiled. These helpers check that.
//

/** [ManifestStamp.status] of a complete, trustworthy producer walk: the only value that can verify. */
internal const val MANIFEST_STAMP_STATUS_OK: String = "ok"

/**
 * Domain-separation prefix for [manifestStampToken]. Must match
 * `OpStreamManifestWriter.STAMP_TOKEN_DOMAIN` in `:interpreter-compiler-pre` (not on this classpath).
 * Drift reads as "not from this build", a warm-restart fall-back: the safe direction.
 */
private const val MANIFEST_STAMP_TOKEN_DOMAIN: String = "hotswan-op-stream-manifest-stamp/v1"

/** The `fp` recorded for a stamped source file that has since vanished; never a real SHA-256. */
private const val MANIFEST_STAMP_MISSING_FP: String = "absent"

/** One `build.sources[]` row: a source file the compile read, and the SHA-256 of its bytes at that moment. */
internal data class ManifestStampSource(val path: String, val fp: String)

/** The manifest's `build` provenance stamp. Absent on older manifests. */
internal data class ManifestStamp(
  val token: String,
  val module: String,
  val status: String,
  val sources: List<ManifestStampSource>,
)

/**
 * The verdict on one manifest's provenance. [Current] is the only value that may back a success claim
 * the device cannot verify itself (the zero-change `Applied`). [Unstamped] is a manifest written before
 * stamps existed: unknown, never "fresh". [NotCurrent] is positive evidence that the file predates the
 * code on disk.
 */
internal sealed class ManifestProvenance {
  /** Every stamped source file still hashes to what the compile recorded: the manifest describes this code. */
  internal object Current : ManifestProvenance()

  /** No `build` stamp (an older manifest): provenance unknown. */
  internal object Unstamped : ManifestProvenance()

  /** Proven not-from-this-code: a source moved, or the producer marked its own walk degraded. */
  internal data class NotCurrent(val detail: String) : ManifestProvenance()
}

/**
 * Recomputes a stamp token, mirroring `OpStreamManifestWriter.stampToken`:
 * `sha256(domain \n module \n status (\n path \t fp)*)` over the path-sorted [sources].
 */
internal fun manifestStampToken(
  module: String,
  status: String,
  sources: List<ManifestStampSource>,
): String = EmittedClassFingerprint.hash(
  buildString {
    append(MANIFEST_STAMP_TOKEN_DOMAIN).append('\n')
    append(module).append('\n')
    append(status)
    for (source in sources.sortedBy { it.path }) {
      append('\n').append(source.path).append('\t').append(source.fp)
    }
  }.toByteArray(Charsets.UTF_8),
)

/**
 * Parses the manifest's `build` stamp. Null when absent or incomplete, which the caller must treat as
 * [ManifestProvenance.Unstamped] (unknown), never as fresh. Never throws.
 */
internal fun parseManifestStamp(manifestJson: String): ManifestStamp? {
  val root = runCatching { MiniJson.parse(manifestJson) }.getOrNull() as? Map<*, *> ?: return null
  val build = root["build"] as? Map<*, *> ?: return null
  val token = build["token"] as? String ?: return null
  val module = build["module"] as? String ?: return null
  val status = build["status"] as? String ?: return null
  val sources = (build["sources"] as? List<*>).orEmpty().mapNotNull { raw ->
    val obj = raw as? Map<*, *> ?: return@mapNotNull null
    val path = obj["path"] as? String ?: return@mapNotNull null
    val fp = obj["fp"] as? String ?: return@mapNotNull null
    ManifestStampSource(path, fp)
  }
  return ManifestStamp(token = token, module = module, status = status, sources = sources)
}

/**
 * Whether [stamp]'s manifest is the output of a compile that saw the code now on disk.
 *
 * The expected token is recomputed from the source files as they are now ([readBytes]), so a manifest
 * from a previous build diverges as soon as any of its files differs or is deleted; `status` and
 * `module` are inside the digest, so a degraded stamp cannot pass as `ok`. Content-derived rather than a
 * per-invocation nonce: the manifest is written in the Kotlin daemon and checked in the Gradle daemon,
 * and a nonce would read stale for every legitimately up-to-date module, while content-addressing is
 * true exactly when Gradle was right to skip the recompile.
 *
 * Degrades toward refusal: an unreadable file, an empty source list or a producer-declared
 * `degraded:…` status all yield [ManifestProvenance.NotCurrent].
 */
internal fun manifestProvenance(
  stamp: ManifestStamp?,
  readBytes: (String) -> ByteArray? = ::readSourceBytesOrNull,
): ManifestProvenance {
  if (stamp == null) return ManifestProvenance.Unstamped
  val module = stamp.module.ifBlank { "this module" }
  if (stamp.status != MANIFEST_STAMP_STATUS_OK) {
    return ManifestProvenance.NotCurrent(
      "the compiler could not produce complete instant-reload data for $module (${stamp.status})",
    )
  }
  if (stamp.sources.isEmpty()) {
    // A stamp with nothing to re-hash proves nothing; treating it as fresh would be an evidence-free green.
    return ManifestProvenance.NotCurrent("instant-reload data for $module carries no source evidence")
  }
  val onDisk = stamp.sources.map { recorded ->
    val fp = runCatching { readBytes(recorded.path) }.getOrNull()
      ?.let { EmittedClassFingerprint.hash(it) }
      ?: MANIFEST_STAMP_MISSING_FP
    ManifestStampSource(recorded.path, fp)
  }
  if (manifestStampToken(stamp.module, stamp.status, onDisk) == stamp.token) return ManifestProvenance.Current
  val moved = stamp.sources.indices
    .filter { stamp.sources[it].fp != onDisk[it].fp }
    .map { File(stamp.sources[it].path).name }
  return ManifestProvenance.NotCurrent(
    if (moved.isEmpty()) {
      // Same digests, different token: the stamp header was altered, or producer and consumer disagree.
      "the instant-reload data for $module failed its build-stamp check"
    } else {
      "your edit was not compiled into the instant-reload data — ${moved.size} file(s) in $module changed " +
        "since it was produced: ${moved.sorted().take(NAMED_REJECTION_LIMIT)}"
    },
  )
}

/** [manifestProvenance] straight off a manifest's JSON text. */
internal fun manifestProvenance(
  manifestJson: String,
  readBytes: (String) -> ByteArray? = ::readSourceBytesOrNull,
): ManifestProvenance = manifestProvenance(parseManifestStamp(manifestJson), readBytes)

/** The bytes of the source file at [path] as they are now, or null when it is gone or unreadable. */
private fun readSourceBytesOrNull(path: String): ByteArray? =
  File(path).takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }

/**
 * The IDE's changed-file list (`-PhotswanIosChangedSources`), split on `,` and the platform path
 * separator, made absolute to compare against the stamp's source paths.
 */
internal fun parseChangedSourcePaths(raw: String?): List<String> =
  raw.orEmpty()
    .split(',', File.pathSeparatorChar)
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .map { runCatching { File(it).absolutePath }.getOrDefault(it) }

/**
 * The declaration keys that appear in more than one of [declsPerManifest] (one entry per manifest, own
 * module first): two modules declaring the same `"<fqName>(<paramTypes>)"`. Duplicates within one
 * manifest are ignored (the producer emits a few, and the gate's last-wins fold handles them); only a
 * cross-manifest clash lets one module's row shadow another's.
 */
internal fun crossManifestDuplicateKeys(declsPerManifest: List<List<ReloadableDecl>>): List<String> {
  val seenIn = HashMap<String, Int>()
  val duplicates = LinkedHashSet<String>()
  declsPerManifest.forEachIndexed { index, decls ->
    for (key in decls.mapTo(LinkedHashSet()) { it.key }) {
      val first = seenIn.putIfAbsent(key, index)
      if (first != null && first != index) duplicates += key
    }
  }
  return duplicates.toList()
}

/**
 * Two different declarations that hash to one funKey. Empty in every ordinary build; otherwise the fast
 * path cannot tell the two apart and must not try.
 *
 * `funKey` is `declKey.hashCode()` ([declKeyToFunKey]), 32 bits, and every device-side map is keyed by
 * it. [crossManifestDuplicateKeys] catches identical strings in two modules, not different strings that
 * hash the same; the request map is keyed by funKey, so the last declaration would win and the other
 * composable would be pushed the wrong body. Unlike that guard, this looks within a manifest too: two
 * different strings colliding inside one module are just as fatal.
 *
 * Deterministic: first collision first, keys within a group sorted. Tested with a real collision:
 * `demo.ScreenAa(kotlin.String)` and `demo.ScreenBB(kotlin.String)` both hash to 1632061948 (the
 * `"Aa"`/`"BB"` pair).
 */
internal fun crossManifestFunKeyCollisions(
  declsPerManifest: List<List<ReloadableDecl>>,
): List<List<String>> {
  val byFunKey = LinkedHashMap<Int, MutableSet<String>>()
  for (decls in declsPerManifest) {
    for (decl in decls) {
      byFunKey.getOrPut(declKeyToFunKey(decl.key)) { LinkedHashSet() } += decl.key
    }
  }
  return byFunKey.values.filter { it.size > 1 }.map { it.sorted() }
}

/**
 * The gate outcome: [allowed], the [offending] keys (named in the `NotApplicable` reason), and
 * [changedReloadable], the changed declarations the fast path is expected to apply.
 *
 * [changedReloadable] is the gate's positive obligation: keys whose fingerprint moved and that are
 * socket-reloadable (`covered ∧ ∈ adapterEligible`), the edits the push must land. The caller holds the
 * device to them ([verifyPushLanded]); an unchanged declaration the device refuses already renders the
 * right thing from its compiled baseline.
 *
 * That expectation holds for an allowed gate only. The gate runs before any socket attempt, so on a
 * refused gate nothing was pushed for these keys either; anything routing on a refusal must treat them
 * as changed and uncarried (see [iosDeltaCandidateFor]).
 */
internal data class FastReloadGate(
  val allowed: Boolean,
  val offending: List<String>,
  val changedReloadable: List<String> = emptyList(),
  /**
   * The subset of [offending] refused because the declaration's signature moved (a parameter default,
   * an annotation, a modifier, a type). Explanatory only, so the refusal can say this change needs the
   * relink ([fastGateRefusalReason]) rather than "not instant-reloadable yet". Listed only when both
   * sides carry a signature digest and they differ; an unknown signature stays generic.
   */
  val signatureChanged: List<String> = emptyList(),
  /**
   * Keys present in `current` and absent from the baseline: new declarations. Already in [offending];
   * split out because a delta installs a body over an existing `HotSwanBlocks.blockFor` site, which a
   * new declaration does not have, so the delta tier refuses it for its own reason. Explanatory only.
   */
  val added: List<String> = emptyList(),
  /** Keys present in the baseline and absent from `current`: deleted declarations. See [added]. */
  val removed: List<String> = emptyList(),
  /**
   * Why a modified declaration was outside the reloadable set (`covered ∧ adapterEligible`), producer
   * half: listed when `covered == false`, i.e. the op-stream producer could not express that body, so
   * there is no stream to push. Explanatory only; a key here is already in [offending].
   */
  val notCovered: List<String> = emptyList(),
  /**
   * Why a modified declaration was outside the reloadable set, adapter half: `covered == true` but no
   * `HotSwanBlocks.blockFor` site, so nothing on the device would read the stream. A key whose coverage
   * is not knowable stays out of both lists: an unprovable reason must produce no reason, never a guess.
   */
  val noAdapterSite: List<String> = emptyList(),
  /**
   * Modified declarations whose key another declaration of this module shares (two `private` top-level
   * declarations of one name in one package). Their copies share one device funKey, so neither an
   * instant push nor a delta can name one of them; the full reload applies them. Already in [offending].
   */
  val declaredTwice: List<String> = emptyList(),
  /**
   * Declarations the session overlay withheld from the modified branch: the gate's own coverage where it
   * otherwise says nothing. Without it, "allowed because the overlay withheld everything" and "allowed
   * because there was nothing to withhold" look the same. Empty on an allow means the overlay changed
   * nothing about the decision.
   */
  val withheldBySession: List<String> = emptyList(),
  /**
   * Why a modified declaration was outside the reloadable set when it is not a body at all: a top-level
   * property, typealias, standalone field or class residue row. The producer marks these
   * `covered = false` ([OpStreamManifestExtension]'s `emitOpaque` arm), which would otherwise give them
   * [notCovered]'s "could not express this body" wording, wrong for a `val`; theme tokens are the shape
   * users hit most.
   *
   * Told apart by the declKey contract ([isFunctionDeclKey]): a function's key is
   * `"<fqName>(<paramTypes>)"`, a property's its bare fq-name. A new manifest field would be missing from
   * every older shard and manifest; the key shape reads the same on old and new artifacts. Already in
   * [offending].
   */
  val notComposable: List<String> = emptyList(),
  /**
   * The keys of [added] and [removed] that are not offending: file-private declarations whose every
   * referencing row the push carries or the device already runs ([admittedPrivate]). Empty unless the
   * gate was asked to admit them.
   */
  val admittedPrivate: List<String> = emptyList(),
)

/**
 * The pure silent-stale gate. The fast path is [FastReloadGate.allowed] iff every changed declaration is
 * a covered composable the socket push can faithfully reload: one the producer converted (`covered`) and
 * the adapter turned into a `HotSwanBlocks.blockFor` site ([adapterEligible]).
 *  - `added`: keys in [current] absent from [baseline] (a new declaration; its device exit may not be
 *    registered yet, so even a covered add forces a full copy first);
 *  - `removed`: keys in [baseline] absent from [current];
 *  - `modified`: keys in both whose fp differs;
 *  - `offending`: `added ∪ removed ∪ {modified, not reloadable}`, less the file-private additions and
 *    removals a resident instant push admits ([admittedPrivate]).
 *
 * `covered` is set by the producer (`:interpreter-compiler-pre`, before Compose lowering) and says
 * nothing about whether the adapter (`:interpreter-compiler`, after lowering) made a site. A composable
 * the adapter bails on (a `@Composable`-valued default, a foreign capture, arity above 9) would pass a
 * `covered`-only gate, install, and stay stale. An empty [adapterEligible] makes nothing reloadable: when
 * in doubt, warm restart. An empty [baseline] makes every key `added` (the full copy then seeds it). An
 * unedited uncovered declaration keeps its fp and stays out of `offending`, so the gate is not
 * over-conservative.
 *
 * Signatures ([baselineSignatures]): the op-stream is produced from the body, while parameter defaults
 * are lifted into the compiled shell by `ReloadableAdapterInjector`, so no push changes what a default
 * evaluates to; a default-only edit would otherwise push an identical body and report `1 update(s)` over
 * an unchanged screen. A modified reloadable declaration is `changedReloadable` only when its signature
 * provably held:
 *  - both digests present and equal: a body-only change, push it;
 *  - both present and different: offending, listed in [FastReloadGate.signatureChanged];
 *  - either side absent: offending. Absent is unknown, never "unchanged"; the cost is one full reload,
 *    which re-seeds the shard with signatures. An unchanged `fp` never reaches this question.
 *
 * Conservative in one narrow case: a private composable that a reloadable caller inline-expands does
 * get its default baked into the caller's stream, but the gate cannot see which callees were expanded,
 * and the edit still lands via the relink.
 */
internal fun fastReloadGate(
  current: List<ReloadableDecl>,
  baseline: Map<String, String>,
  adapterEligible: Set<String>,
  /**
   * `declKey → signature digest` as of the last delivery that refreshed the device: the
   * [BASELINE_SIGNATURE_KEY_PREFIX] rows of the same shards as [baseline]. A missing key has an unknown
   * prior signature; the default refuses every modified covered declaration until a full reload
   * re-seeds.
   */
  baselineSignatures: Map<String, String> = emptyMap(),
  /**
   * Declarations the device has attested it runs at exactly this compile's fingerprint. Such a key skips
   * the modified branch entirely, entering neither `offending`, `changedReloadable` nor the diagnostic
   * sets (subtracting afterwards would leave it in `changedReloadable`, which two revert refusals are
   * computed from). It must not touch `added`/`removed`: a declaration that appeared or vanished is
   * refused regardless.
   *
   * Given the same set, this subsumes [iosDeltaCandidateFor]'s `alreadyLive` subtraction. That one is
   * kept because this parameter is defaulted, so a caller that does not thread it would otherwise
   * silently lose the narrowing.
   */
  sessionLive: Set<String> = emptySet(),
  /** The shards' [BASELINE_COPIES_KEY_PREFIX] rows ([baselineCopies]); see [sharedKeyCopyChanges]. */
  baselineCopies: Map<String, List<String>> = emptyMap(),
  /**
   * Whether an added or removed file-private declaration may be admitted ([admittedPrivate]). Only a
   * resident save's instant push asks: it compiles against the installed build, so its producer expands
   * a file-private callee the app never registered, and its audit refuses any id the app lacks.
   */
  admitPrivate: Boolean = false,
  /** The shards' [BASELINE_CALLERS_KEY_PREFIX] rows ([baselineCallers]), the only way a removal is admitted. */
  baselineCallers: Map<String, List<String>> = emptyMap(),
): FastReloadGate {
  val currentFp = current.associate { it.key to it.fp }
  // For a key several declarations share, `moved` is a change to one of its copies, never the last-wins
  // fingerprint below, which could hide an edit to an earlier copy.
  val shared = current.groupingBy { it.key }.eachCount().filterValues { it > 1 }.keys + baselineCopies.keys
  val copyChanged = sharedKeyCopyChanges(current, baseline, baselineCopies)
  val currentSig = current.associate { it.key to it.sigFp }
  // Reloadable over the socket: the producer covered it (a fresh op-stream is carried) and the adapter
  // made a `blockFor` site for it (something consumes the op-stream). `covered` alone is not enough.
  val reloadable = current.asSequence()
    .filter { it.covered && it.key in adapterEligible }
    .mapTo(HashSet()) { it.key }
  val coveredByKey = current.associate { it.key to it.covered }
  val offending = LinkedHashSet<String>()
  val changedReloadable = LinkedHashSet<String>()
  val signatureChanged = LinkedHashSet<String>()
  val notCovered = LinkedHashSet<String>()
  val notComposable = LinkedHashSet<String>()
  val noAdapterSite = LinkedHashSet<String>()
  val declaredTwice = LinkedHashSet<String>()
  // The gate's own coverage on the allow path: without it, "the gate allowed" and "the gate had nothing
  // to look at" are the same observation.
  val withheldBySession = LinkedHashSet<String>()
  val added = currentFp.keys - baseline.keys
  val removed = baseline.keys - currentFp.keys
  offending += added
  offending += removed
  for ((key, fp) in currentFp) {
    // A modified declaration is offending unless it is a socket-reloadable composable (covered and
    // adapted) whose signature provably did not move (the push carries the body and nothing else).
    val moved = if (key in shared) key in copyChanged else baseline[key] != fp
    if (key in baseline && moved && key in sessionLive) withheldBySession += key
    if (key in baseline && moved && key !in sessionLive) {
      val now = currentSig[key]
      val before = baselineSignatures[key]
      when {
        key !in reloadable -> {
          offending += key
          if (key in shared) declaredTwice += key
          // Say which half of `covered ∧ adapterEligible` failed; unknown coverage joins neither list.
          when (coveredByKey[key]) {
            // Within the producer half, tell a body the producer could not express from a declaration
            // that has none. See [FastReloadGate.notComposable].
            false -> if (isFunctionDeclKey(key)) notCovered += key else notComposable += key
            true -> noAdapterSite += key
            else -> Unit
          }
        }
        key in shared -> {
          offending += key
          declaredTwice += key
        }
        now != null && before != null && now == before -> changedReloadable += key
        else -> {
          offending += key
          // Only a proven divergence is reported as a signature change.
          if (now != null && before != null) signatureChanged += key
        }
      }
    }
  }
  // After the loop, which settles what the device will run for every modified row.
  val admitted = if (admitPrivate) {
    admittedPrivate(current, added, removed, baselineCallers, live = changedReloadable + withheldBySession)
  } else {
    emptySet()
  }
  offending -= admitted
  return FastReloadGate(
    allowed = offending.isEmpty(),
    offending = offending.toList(),
    changedReloadable = changedReloadable.toList(),
    signatureChanged = signatureChanged.toList(),
    added = added.toList(),
    removed = removed.toList(),
    notCovered = notCovered.toList(),
    notComposable = notComposable.toList(),
    noAdapterSite = noAdapterSite.toList(),
    declaredTwice = declaredTwice.toList(),
    withheldBySession = withheldBySession.toList(),
    admittedPrivate = admitted.sorted(),
  )
}

/**
 * The added and removed declarations an instant push can leave out. A file-private function or
 * property is reachable only from its own file, so its presence changes the meaning of exactly the rows
 * that reference it: now ([ReloadableDecl.callers]) for an addition, when the baseline was taken
 * ([baselineCallers]) for a removal. When every such row is [live] after this save (pushed, or already
 * running at this fingerprint) or is itself admitted, the device runs no code that sees the difference.
 * An unchanged referencing row keeps it offending: an overload the addition shadows (or the removal
 * unshadows) whose uncovered caller's text did not move while its call did.
 *
 * Computed as the greatest fixpoint, so declarations that only reference each other stand or fall
 * together. The other half of the proof (the push must not name what the app lacks) is the producer's
 * expansion plus the resident audit.
 */
internal fun admittedPrivate(
  current: List<ReloadableDecl>,
  added: Collection<String>,
  removed: Collection<String>,
  baselineCallers: Map<String, List<String>>,
  live: Set<String>,
): Set<String> {
  val rowsByKey = current.groupBy { it.key }
  val callersOf = HashMap<String, Set<String>>()
  for (key in added) {
    val rows = rowsByKey[key] ?: continue
    // Every row under the key must be file-private: a public one of the same key is visible to other modules.
    if (rows.any { it.callers == null }) continue
    callersOf[key] = rows.flatMapTo(HashSet()) { it.callers.orEmpty() }
  }
  for (key in removed) callersOf[key] = baselineCallers[key]?.toSet() ?: continue
  val admitted = HashSet(callersOf.keys)
  while (true) {
    val dropped = admitted.filterTo(HashSet()) { key -> callersOf.getValue(key).any { it !in live && it !in admitted } }
    if (dropped.isEmpty()) return admitted
    admitted -= dropped
  }
}

/**
 * The user-facing reason for a blocked [gate], inside `hotswan-ios: instant reload unavailable (…)`.
 *
 * When every offending declaration was refused for one nameable reason, that reason is stated with the
 * names, since the generic wording implies HotSwan cannot handle the composable at all. Each requires
 * that it accounts for the whole offending set:
 *  - the signature or a default moved;
 *  - [FastReloadGate.notComposable]: not a composable body (a property, typealias or class);
 *  - [FastReloadGate.notCovered]: the producer could not express the body;
 *  - [FastReloadGate.declaredTwice]: another declaration shares the name;
 *  - [FastReloadGate.noAdapterSite]: no site on the device would read the stream;
 *  - [FastReloadGate.added] / [FastReloadGate.removed], separately or together (a rename is one add
 *    plus one remove).
 *
 * Any other mix keeps the head `edit not instant-reloadable yet: ` byte-for-byte, since readers key on
 * it; the list after it discloses its cut ([namedInGateOrder]) and the `(mixed: …)` tail counts each
 * class ([mixComposition]). An unknowable coverage gives no specific reason rather than a guess.
 * [FastReloadGate.signatureChanged] is a subset of [FastReloadGate.offending], so equal sizes mean equal
 * sets.
 */
internal fun fastGateRefusalReason(gate: FastReloadGate): String = when {
  gate.signatureChanged.isNotEmpty() && gate.signatureChanged.size == gate.offending.size ->
    "a signature/default change needs a full reload: ${namedOrSummarised(gate.signatureChanged)}"
  // Each single-reason arm applies only when it explains every offending key. A declaration with no
  // body at all (a top-level `val`, a typealias, a class residue row) is not a producer failure; see
  // [FastReloadGate.notComposable].
  gate.notComposable.isNotEmpty() && gate.notComposable.size == gate.offending.size ->
    "what changed is not a composable body — a top-level property, typealias or class declaration — so " +
      "there is no op-stream for the instant path to carry; the full reload will: " +
      namedOrSummarised(gate.notComposable)
  gate.notCovered.isNotEmpty() && gate.notCovered.size == gate.offending.size ->
    "the op-stream producer could not express this body, so the instant path has nothing to carry — " +
      "the full reload will: ${namedOrSummarised(gate.notCovered)}"
  gate.declaredTwice.isNotEmpty() && gate.declaredTwice.size == gate.offending.size ->
    "another declaration in this package shares this name (a private one in another file), and the instant " +
      "path addresses a composable by name, so it cannot update just one of them; the full reload will: " +
      namedOrSummarised(gate.declaredTwice)
  gate.noAdapterSite.isNotEmpty() && gate.noAdapterSite.size == gate.offending.size ->
    "no reload adapter site consumes this composable, so an instant push would not be read and the " +
      "screen would stay stale — the full reload will apply it: ${namedOrSummarised(gate.noAdapterSite)}"
  // The declaration set moved rather than a body. "Absent from the baseline" has two causes the gate
  // cannot tell apart (the declaration is new, or the shard belongs to a different install), so the
  // sentence states the observable and names both.
  gate.added.isNotEmpty() && gate.removed.isEmpty() && gate.added.size == gate.offending.size ->
    "the running app has no reloadable site for this declaration — it is newly added, or the app was " +
      "built from different sources; the instant path installs over existing sites, so the full " +
      "reload will: ${namedOrSummarised(gate.added)}"
  gate.removed.isNotEmpty() && gate.added.isEmpty() && gate.removed.size == gate.offending.size ->
    "a declaration was deleted, and the runtime has install but no uninstall, so no instant push can " +
      "take it back — the full reload will: ${namedOrSummarised(gate.removed)}"
  // A rename is one add plus one remove; nothing about the composable is unsupported.
  gate.added.isNotEmpty() && gate.removed.isNotEmpty() &&
    gate.added.size + gate.removed.size == gate.offending.size ->
    "the set of declarations changed (${gate.added.size} added, ${gate.removed.size} removed), which " +
      "the instant path cannot do — it installs bodies over existing sites and cannot add or drop one; " +
      "the full reload will: ${namedOrSummarised(gate.added + gate.removed)}"
  else -> "edit not instant-reloadable yet: ${namedInGateOrder(gate.offending)}${mixComposition(gate)}"
}

/**
 * A refusal's names in the gate's order (adds, removals, then modifications), with the cut disclosed.
 * Not [namedOrSummarised], which sorts and would bury the adds at the top of a mixed refusal.
 */
internal fun namedInGateOrder(names: List<String>, limit: Int = NAMED_REJECTION_LIMIT): String {
  if (names.size <= limit) return names.toString()
  return names.take(limit).toString() + " (+${names.size - limit} more)"
}

/**
 * What a mixed refusal is made of, one count per class the gate split out, so a set change cannot hide
 * inside the generic sentence. Empty classes are not named; a gate that split nothing out yields `""`.
 */
internal fun mixComposition(gate: FastReloadGate): String {
  val parts = buildList {
    if (gate.added.isNotEmpty()) add("${gate.added.size} added")
    if (gate.removed.isNotEmpty()) add("${gate.removed.size} removed")
    if (gate.signatureChanged.isNotEmpty()) add("${gate.signatureChanged.size} signature changed")
    if (gate.notComposable.isNotEmpty()) add("${gate.notComposable.size} not a composable body")
    if (gate.notCovered.isNotEmpty()) add("${gate.notCovered.size} not expressible by the producer")
    if (gate.noAdapterSite.isNotEmpty()) add("${gate.noAdapterSite.size} with no adapter site")
    if (gate.declaredTwice.isNotEmpty()) add("${gate.declaredTwice.size} sharing a name with another declaration")
  }
  return if (parts.isEmpty()) "" else " (mixed: ${parts.joinToString(", ")})"
}

/**
 * The device funKey of a manifest declaration [declKey]. The producer hashes the same
 * `"<fqName>(<paramTypes>)"` string into the 32-bit funKey it writes to `composables[].funKey` and that
 * `HotSwanBlocks.blockFor` is keyed by (`OpStreamProducer.stableKey(...).hashCode()`), and
 * `String.hashCode()` is identical on the JVM and on Kotlin/Native by specification (which `FunKey.kt`
 * relies on too).
 */
internal fun declKeyToFunKey(declKey: String): Int = declKey.hashCode()

/**
 * Whether the device's `Ok` reply proves the user's edit landed: `null` when it does, otherwise the
 * refusal sentence.
 *
 * A partial rejection is not automatically a failure: every push carries every covered op-stream in the
 * module set, so a composable the device can never install is refused on every reload, and treating any
 * rejection as failure would disable the fast path for good. What matters is whether the device refused
 * something the reload had to apply: [requiredFunKeys], the gate's [FastReloadGate.changedReloadable].
 *
 * The shortfall (`installedCount < pushedCount`) is the ground truth, and the rejection trailer only
 * explains it. It is trusted only when it accounts for the whole shortfall, since an unreported refusal
 * could be the edit. That covers a runtime without the trailer (`null`) and one that answers "nothing
 * rejected" while installing fewer streams than it was sent.
 *
 *  - `installedCount >= pushedCount`: nothing was refused, accept;
 *  - a reported rejection is required: reject and name the composables ([nameOf]);
 *  - the reported rejections account for the whole shortfall and none is required: accept (the
 *    incidental-rejection case);
 *  - part of the shortfall is unaccounted for: reject when anything was required, accept only when the
 *    reload had no obligation. The fall-back is the warm restart, so the edit still lands.
 */
internal fun verifyPushLanded(
  installedCount: Int,
  pushedCount: Int,
  rejectedFunKeys: List<Int>?,
  requiredFunKeys: Set<Int>,
  nameOf: (Int) -> String?,
  /**
   * Why the device refused a funKey: the `Ok` reply's rejection-reason trailer
   * (`Messages.OpStreamReloadResponse.Ok.rejectionReasons`), typically an op index plus a sentence.
   * Defaults to "unknown", as from an older device. Only the blocking branch uses it.
   */
  reasonOf: (Int) -> String? = { null },
): String? {
  if (installedCount >= pushedCount) return null // every pushed stream installed; nothing to doubt
  // Name at most [NAMED_REJECTION_LIMIT] and say when the list was cut: the names are sorted, so a
  // developer whose composable sorts past the limit would otherwise see only declarations they never
  // touched.
  val describe = { keys: List<Int> -> namedOrSummarised(keys.map { nameOf(it) ?: "funKey=$it" }) }
  // Distinct: the device names one funKey per refused stream, so a duplicate cannot excuse a second miss.
  val reported = rejectedFunKeys?.distinct().orEmpty()
  val blocking = reported.filter { it in requiredFunKeys }
  if (blocking.isNotEmpty()) {
    return "the app declined the edited composable(s) ${describe(blocking)} — " +
      "their update could not be applied, so the edit would have stayed stale" +
      deviceRejectionReasons(blocking, nameOf, reasonOf)
  }
  val unaccounted = (pushedCount - installedCount) - reported.size
  // Fully explained, and nothing the edit needed was among the refusals: a genuine success.
  if (rejectedFunKeys != null && unaccounted <= 0) return null
  if (requiredFunKeys.isEmpty()) return null // nothing had to land, so a partial install cannot hide an edit
  val why = if (rejectedFunKeys == null) {
    "the app runs an older HotSwan runtime that cannot say which ones were declined"
  } else {
    "it named only ${reported.size} of them, leaving $unaccounted declined update(s) unaccounted for"
  }
  return "the app applied $installedCount of $pushedCount pushed update(s) and $why — the edit " +
    "${describe(requiredFunKeys.toList())} cannot be proven to have landed. Rebuild + reinstall the app " +
    "to restore instant reload"
}

/** How many declarations [verifyPushLanded] names before it summarises the rest as `(+N more)`. */
internal const val NAMED_REJECTION_LIMIT: Int = 6

/**
 * Whether [key] is a manifest declaration key for a function rather than a property, typealias or class
 * row. The declKey contract is `"<fqName>(<paramTypes>)"`, so a function key ends in `)`, and a bare
 * fq-name cannot contain `(`. (A backtick-quoted name like `` `odd(x)` `` can, which is why this only
 * selects between two wordings of a refusal and never changes what the gate allows.)
 */
internal fun isFunctionDeclKey(key: String): Boolean = key.endsWith(")") && key.contains('(')

/**
 * `[a, b, c] (+N more)`: names at most [limit] and says when the list was cut, since a silently
 * truncated list reads as complete. Sorted, so the same set always renders the same string.
 */
internal fun namedOrSummarised(names: Collection<String>, limit: Int = NAMED_REJECTION_LIMIT): String {
  val sorted = names.sorted()
  if (sorted.size <= limit) return sorted.toString()
  return sorted.take(limit).toString() + " (+${sorted.size - limit} more)"
}

/**
 * The device's own reason, appended to a blocking refusal: `". The app's reason(s): <decl>: <reason>;
 * …"`, or `""` when the device reported none (an older runtime, or a refusal it could not explain).
 * Ordered by declaration name like [verifyPushLanded]'s names, capped at [NAMED_REJECTION_LIMIT] with
 * the remainder disclosed. Blank reasons are skipped: the runtime never stores one, so a blank means a
 * truncated trailer.
 */
internal fun deviceRejectionReasons(
  blocking: List<Int>,
  nameOf: (Int) -> String?,
  reasonOf: (Int) -> String?,
): String {
  val explained = blocking
    .mapNotNull { key -> reasonOf(key)?.takeIf { it.isNotBlank() }?.let { (nameOf(key) ?: "funKey=$key") to it } }
    .sortedBy { it.first }
  if (explained.isEmpty()) return ""
  // The reason text is device-authored, and every host consumer of these lines is line-scoped (the IDE
  // folds `hotswan-ios: the app declined[^\n]*` and picks failure reasons per line), so a newline would
  // split the line. Flattened here, where both the blocking and the incidental branch pass.
  val flatten = { s: String -> s.replace('\n', ' ').replace('\r', ' ').trim() }
  val shown = explained.take(NAMED_REJECTION_LIMIT)
    .joinToString("; ") { (name, reason) -> "${flatten(name)}: ${flatten(reason)}" }
  val more = if (explained.size > NAMED_REJECTION_LIMIT) " (+${explained.size - NAMED_REJECTION_LIMIT} more)" else ""
  return ". The app's reason(s): $shown$more"
}

/**
 * Pushes an op-stream reload to the booted app's socket server, or reports why the fast path does not
 * apply so the caller falls back to the framework copy. Pure (no Gradle types), tested against a
 * loopback [java.net.ServerSocket]. Never throws.
 *
 *  1. `<documents>/hotswan_v2_port` missing, blank or non-numeric gives
 *     [OpStreamPushResult.NotApplicable]. The same read yields the `image=` token
 *     ([parseIosServerImage]), the identity this push expects to reach, published on the request and
 *     compared with the reply ([iosImageMismatchOrNull]).
 *  2. No readable manifest among [manifestFile] + [dependencyManifestFiles], or a merged `count==0`,
 *     gives [OpStreamPushResult.NotApplicable].
 *  3. Connect to `127.0.0.1:<port>` ([connectTimeoutMs], `soTimeout=`[readTimeoutMs], `tcpNoDelay`),
 *     write [Protocol.encodeOpStreamReloadRequest] and read the `0x1C` reply: `Ok` gives
 *     [OpStreamPushResult.Applied], `RestartRequired`/`Failed` give [OpStreamPushResult.Failed], and
 *     any `IOException` or timeout gives [OpStreamPushResult.NotApplicable] (`"unreachable: …"`).
 *
 * Each of [dependencyManifestFiles] (another project module's manifest) is folded into the same three
 * values as the own manifest: the gate's `current` set, the `adapterEligible` ground truth (from each
 * manifest's own [ADAPTER_SUBJECTS_FILE_NAME] sibling) and the pushed op-stream map.
 */
internal fun pushOpStreamReloadOverSocket(
  documents: File,
  manifestFile: File?,
  dependencyManifestFiles: List<File> = emptyList(),
  buildId: String,
  pluginVersion: String,
  baselineFile: File? = null,
  /**
   * The simulator this push targets, the key of the baseline shards' container records
   * ([baselineTrustedForContainer]). `null` compares only a legacy bare record.
   */
  udid: String? = null,
  connectTimeoutMs: Int = 1500,
  readTimeoutMs: Int = 3000,
  /**
   * The IDE's changed-file set for this reload (`-PhotswanIosChangedSources`, see
   * [HotReloadIosTask.changedSourcePaths]). A non-empty set intersecting the manifests' compiled sources
   * contradicts a zero-changed-declaration gate result, so the evidence-free zero-update success is
   * refused and the full leg applies the file. Empty by default.
   */
  changedSourcePaths: Collection<String> = emptyList(),
  /**
   * How a stamped source file's current bytes are read, for [manifestProvenance]. Injectable for tests;
   * production reads the real files, which is the point: the expected token comes from bytes the
   * manifest does not control.
   */
  readStampedSource: (String) -> ByteArray? = ::readSourceBytesOrNull,
  /**
   * Sink for diagnostic notes that must not change the outcome (the false-covered ID-parity audit,
   * [OpStreamIdParityAudit]). The task passes `logger::quiet`; every note carries
   * [IOS_DIAGNOSTIC_NOTE_HEAD]. A no-op by default.
   */
  note: (String) -> Unit = {},
  /**
   * How the device's `0x1D` reload-health ledger is read right after a successful push; the real poll
   * by default, injectable for tests. A null result is [IosHealthVerdict.Silent]. The second argument is
   * how long to wait first: 0 once the render confirm says every gate this push armed is consumed
   * ([iosGatesJudged]), otherwise what is left of [IOS_HEALTH_SETTLE_MS].
   */
  reloadHealth: (Int, Long) -> IosReloadHealth? = { port, settleMs -> pollIosReloadHealth(port, settleMs) },
  /**
   * How the zero-update path contacts the device. That branch pushes nothing, so without this it would
   * report success on filesystem evidence alone; see [iosZeroUpdateRefusalOrNull]. The real probe by
   * default, injectable for tests.
   */
  instantProbe: (Int) -> IosInstantProbe = ::probeIosInstantPath,
  /**
   * How the host asks the app what it already holds installed: the real `0x13` poll by default, so the
   * second term of `device = baseline + installed blocks` is consulted wherever a revert could otherwise
   * be reported as applied. Null is unknown, and the host-side record then decides alone
   * ([iosUnaccountedInstallRefusalOrNull]), but only where the app has otherwise proven it is alive.
   *
   * The zero-update branch asks on every such save: with `changedReloadable == ∅` the app's count is the
   * only witness that tells an honest no-op from a revert. The push path asks only when the record names
   * a key this build is not re-sending, or is empty; an ordinary edit loop opens no second socket.
   */
  installedBlocks: (Int) -> IosInstalledBlocks? = ::pollIosInstalledBlocks,
  /**
   * How a revert is settled on the device: drop the named blocks and report the registry that remains
   * ([sendIosUninstall]). Injectable for tests.
   */
  uninstall: (Int, String?, IntArray, List<String>) -> IosUninstallOutcome =
    { p, image, keys, literals -> sendIosUninstall(p, image, keys, literals) },
  /**
   * How the session record's third admission reads the device's revert ledger ([iosSessionLiveDecls]).
   * Separate from [reloadHealth] because it must not wait [IOS_HEALTH_SETTLE_MS] (nothing was pushed on
   * the path that asks), and it is called at most once, only on a gate refusal and only when a record
   * claims something this compile has not moved. Injectable for tests.
   */
  sessionLedger: (Int) -> IosReloadHealth? = ::pollIosSessionLedger,
  /**
   * How the host asks what the composition did with the push it just made: the `0x1F` `opstream` render
   * confirm, injectable for tests. Best-effort: `null` (older runtime, unreachable app, unparseable body)
   * yields [IosRenderVerdict.Unanswered] and does not change the outcome. The second argument caps the
   * device's wait: [IOS_HEALTH_SETTLE_MS] when the ask stands in for the settle sleep,
   * [IOS_RENDER_CONFIRM_WAIT_MS] for the report when it could not.
   */
  renderConfirm: (Int, Long) -> IosRenderConfirm? = { port, waitMs -> confirmIosOpStreamRender(port, waitMs) },
  /**
   * Wall clock for the health attribution window ("was the revert recorded after this push left?").
   * Injectable for tests.
   */
  clock: () -> Long = System::currentTimeMillis,
  /**
   * The task's stage clock. Only the socket round trip and the post-push settle are recorded here,
   * because they happen inside the caller's fast-path bracket and would otherwise be attributed to the
   * gate. The default is a throwaway clock per call.
   */
  stages: IosStageClock = IosStageClock(),
  /** False waits the fixed [IOS_HEALTH_SETTLE_MS] before the ledger read; see [iosSettleByConfirm]. */
  settleByConfirm: Boolean = iosSettleByConfirm(),
  /**
   * A resident save rides the delta even where the gate would allow the instant push: its op-streams
   * come from a unit compile whose parity with the module compile is not proven for every shape, while
   * its delta is compiled code. A save that moved nothing takes the ordinary path, which settles it
   * without a push. Overridden by [residentInstantIds].
   */
  residentDeltaOnly: Boolean = false,
  /**
   * With [residentDeltaOnly], the ids the installed build registered (its own and its dependency
   * modules'): the gate may then allow the instant push, and every id the pushed streams name must be
   * one of these. The unit's registrar never reached the app, so an id only it registered would be
   * refused on the device; this refuses it first, with no delta candidate, and the caller asks again
   * without the instant push. Null keeps the delta-only rule.
   */
  residentInstantIds: Set<Int>? = null,
  /** Told when [residentInstantIds] let an edit past the gate to the instant push: the only save a miss is asked again for. */
  residentInstantTried: () -> Unit = {},
  /**
   * A resident revert: no unit and no module compile ran, so this save has nothing to send. Only a gate
   * that finds every declaration back at its baseline may go on, to the zero-update branch that settles
   * it.
   */
  zeroUpdateOnly: Boolean = false,
  /** The scope of `literal-keys/` the compile writes ([iosLiteralKeysDir]); null reads the shared directory. */
  literalKeysScope: String? = null,
  /** The installed build's kept sidecars, whose literal manifests say which file texts it was built from. */
  installedSidecars: File? = null,
  /**
   * With [residentInstantIds], lets the gate admit an added or removed file-private declaration whose
   * every referencing row the push carries ([admittedPrivate]); `-PhotswanIosAddedPrivate=false` turns
   * it off.
   */
  addedPrivate: Boolean = false,
): OpStreamPushResult {
  // 1. Device server port (our own local file, so any valid TCP port is accepted).
  val portFileText = File(documents, HOTSWAN_PORT_FILE_NAME)
    .takeIf { it.isFile }
    ?.let { runCatching { it.readText() }.getOrNull() }
  val port = portFileText
    ?.let { parseIosServerPort(it) }
    // No port file means the app never published a connection (or the container is a dead
    // simulator's leftovers), not a payload this app declined; see `appUnreachable`.
    ?: return OpStreamPushResult.NotApplicable(
      "app not reachable (no reload connection yet)",
      appUnreachable = true,
    )
  // From the same read, which Kotlin/Native image published that port ([parseIosServerImage]). This
  // task holds both halves of the identity check: the port file and the reply. Null on apps without the
  // `image=` line, which publish no expectation and get no comparison.
  val expectedImageId = portFileText?.let(::parseIosServerImage)
  // A stopped composition takes nothing this arm can send: an install, an uninstall and "nothing to
  // push" all wait on a recomposition that never comes. Asked once, first, so this save becomes the full
  // reload, whose warm restart starts a new composition.
  iosCompositionStopped(runCatching { sessionLedger(port) }.getOrNull(), clock())
    ?.takeIf { !it.byThisPush }
    ?.let { return OpStreamPushResult.Failed(it.message) }

  // 2. Op-stream manifests to wire request. The own module's manifest comes first and the dependency
  // manifests follow in the caller's deterministic order, so the merge is reproducible.
  val readManifest = { file: File ->
    file.takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.takeIf { it.isNotBlank() }
      ?.let { ManifestSource(file, it) }
  }
  val ownManifest = manifestFile?.let(readManifest)
  // When an own manifest is configured it must be readable: proceeding on the dependency manifests alone
  // would hide every entry-module declaration from the gate, so an edit to one would pass vacuously.
  if (manifestFile != null && ownManifest == null) return OpStreamPushResult.NotApplicable("no instant-reload data (build the app once)")
  val manifests: List<ManifestSource> =
    listOfNotNull(ownManifest) + dependencyManifestFiles.mapNotNull(readManifest)
  if (manifests.isEmpty()) return OpStreamPushResult.NotApplicable("no instant-reload data (build the app once)")
  // A present but unparseable manifest is worse than an absent one: [parseReloadableDecls] would degrade
  // it to an empty list and its module would vanish from the gate's `current` set. Refuse outright.
  manifests.firstOrNull { runCatching { MiniJson.parse(it.json) }.getOrNull() !is Map<*, *> }
    ?.let { return OpStreamPushResult.NotApplicable("unreadable instant-reload data: ${it.file.path}") }

  // A decl key carries no file-facade class, so two modules sharing a package can declare the same key
  // (a `private` or `internal` top-level fun or val). [fastReloadGate] folds `current` last-wins, so a
  // dependency's unchanged entry would shadow an edited entry-module declaration, permanently (the
  // promotion folds in the same order). Refuse and name the ambiguity. Duplicates within one manifest
  // are left alone.
  val declsPerManifest: List<List<ReloadableDecl>> = manifests.map { parseReloadableDecls(it.json) }
  val ambiguous = crossManifestDuplicateKeys(declsPerManifest)
  if (ambiguous.isNotEmpty()) {
    return OpStreamPushResult.NotApplicable("declared in more than one module: ${ambiguous.take(6)}")
  }
  // Two different declarations hashing to one funKey: every device map is keyed by it, so one composable
  // would get the other's body silently. Refusing costs one full reload. See
  // [crossManifestFunKeyCollisions].
  val collisions = crossManifestFunKeyCollisions(declsPerManifest)
  if (collisions.isNotEmpty()) {
    return OpStreamPushResult.NotApplicable(
      "two declarations share one funKey (${declKeyToFunKey(collisions.first().first())}), so the " +
        "instant path cannot tell them apart: ${collisions.first()}",
    )
  }

  // Build provenance, before any gate arithmetic: [ManifestProvenance.NotCurrent] is positive evidence
  // the manifest predates the code on disk (or the producer marked its walk degraded), so a push built
  // from it describes replaced code; refuse. [ManifestProvenance.Unstamped] keeps the push but cannot
  // back the zero-update success below.
  val stamps: List<ManifestStamp?> = manifests.map { parseManifestStamp(it.json) }
  val provenance: List<ManifestProvenance> = stamps.map { manifestProvenance(it, readStampedSource) }
  provenance.filterIsInstance<ManifestProvenance.NotCurrent>().firstOrNull()
    ?.let { return OpStreamPushResult.NotApplicable(it.detail, buildOutputStale = true) }

  // 2b. Silent-stale safety gate, before any socket attempt: take the fast path only if every changed
  // top-level declaration (against the last framework-copy baseline) is a covered composable the push
  // carries. A miss returns NotApplicable (fast task: fall back; full task: copy, which re-seeds).
  //
  // The baseline is read as one shard per manifest ([BASELINE_SHARD_FILE_NAME]): the own module's is
  // [baselineFile], each dependency's is its manifest's sibling. A shard whose container record does not
  // match this simulator's install and content ([baselineTrustedForContainer]), or whose launch record
  // no longer holds ([baselineTrustedForRunningApp]), is dropped, so the gate falls back and the full
  // task re-seeds it.
  val currentContainerId = documents.parentFile?.name
  val baselineShards: List<File> = listOfNotNull(baselineFile) +
    manifests.filter { it.file != ownManifest?.file }
      .mapNotNull { source -> source.file.parentFile?.let { File(it, BASELINE_SHARD_FILE_NAME) } }
  val baselineFingerprints = LinkedHashMap<String, String>()
  val baselineSignatures = LinkedHashMap<String, String>()
  // Each module's shared keys and their copies ([sharedKeyCopyChanges]).
  val baselineCopyRows = LinkedHashMap<String, List<String>>()
  val baselineCallerRows = LinkedHashMap<String, List<String>>()
  // The promotion rows, unioned the same way; a shard without them contributes nothing, which
  // [promotionLostSince] reads as "lost nothing".
  val baselinePromotion = LinkedHashSet<String>()
  // The launch the app is in, and the modules a relaunch took the baseline from, reported once below.
  val currentLaunch = iosContainerLaunchStamp(documents)
  val relaunchDropped = sortedSetOf<String>()
  // Whether every shard the gate reads proves the app runs what it describes, which lets a zero-update
  // call itself a no-op. Computed whatever the launch-witness switch says, because it is a claim.
  var runningAppProven = udid != null
  for (shard in baselineShards) {
    val sidecarText = File(shard.parentFile, "${shard.name}$BASELINE_CONTAINER_SUFFIX")
      .takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
    // Read before the trust check, which asks whether this simulator's record names this content.
    val text = shard.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
    if (!baselineTrustedForContainer(sidecarText, udid, currentContainerId, baselineShardDigest(text))) {
      continue
    }
    val launchText = File(shard.parentFile, "${shard.name}$BASELINE_LAUNCH_SUFFIX")
      .takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
    val digest = baselineShardDigest(text)
    if (!baselineTrustedForRunningApp(sidecarText, launchText, udid, currentContainerId, digest, currentLaunch)) {
      if (launchedSinceRecord(launchText, udid, digest)) relaunchDropped += generatedSidecarModuleName(shard)
      continue
    }
    if (udid == null || !launchRecordProves(launchText, udid, digest, currentLaunch)) runningAppProven = false
    // Split fingerprints from the `@sig:` and other namespaced rows before the gate sees them: a
    // namespaced key left in the fingerprint map would read as a permanent `removed`.
    val shardRows = EmittedClassFingerprint.parse(text)
    val (shardFingerprints, shardSignatures, shardPromotion) = splitBaselineShard(shardRows)
    baselineCopyRows += baselineCopies(shardRows)
    baselineCallerRows += baselineCallers(shardRows)
    baselinePromotion += shardPromotion.keys
    // Later shards win a key two of them carry, which only happens with an old single-file union
    // baseline, where the dependency's own shard is the more specific one.
    baselineFingerprints += shardFingerprints
    baselineSignatures += shardSignatures
  }
  iosBaselineRelaunchNote(relaunchDropped)?.let { note(IOS_DIAGNOSTIC_NOTE_HEAD + it) }
  // The adapter's ground truth: the composables turned into `HotSwanBlocks.blockFor` sites, read from
  // `op-stream-adapter-subjects.json` beside each manifest and unioned. The gate intersects it with
  // `covered`; absent or unreadable yields nothing, so a missing sidecar is conservative (warm restart).
  val adapterEligible: Set<String> = manifests.flatMapTo(HashSet()) { source ->
    source.file.parentFile
      ?.let { File(it, ADAPTER_SUBJECTS_FILE_NAME) }
      ?.takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.let { parseAdapterSubjects(it) }
      ?: emptySet()
  }
  // The current promotion set, read per manifest like [adapterEligible]. A module whose compile predates
  // the sidecar contributes nothing, the same as "promoted nothing" for [promotionLostSince].
  val currentPromotion: Set<String> = manifests.flatMapTo(LinkedHashSet()) { source ->
    source.file.parentFile
      ?.let { File(it, PROMOTION_SET_FILE_NAME) }
      ?.takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.let { parsePromotionSet(it) }
      ?: emptyList()
  }
  // The callers of every `EARLY_RETURN_GROUP_EXIT`-excluded composable, read per manifest: the second
  // half of the crash-cell predicate in [iosDeltaRouteFor] (the first is `promotionLost`).
  val earlyReturnCallers: Set<String> = manifests.flatMapTo(LinkedHashSet()) { source ->
    source.file.parentFile
      ?.let { File(it, ADAPTER_EXCLUSIONS_FILE_NAME) }
      ?.takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.let { parseEarlyReturnCallers(it) }
      ?: emptySet()
  }
  // `declKey → fp` for the set the gate diffs (duplicate keys were refused above): read by the delta
  // candidate's `alreadyLive` and by the record a proven install writes.
  val currentFingerprints: Map<String, String> = declsPerManifest.flatten().associate { it.key to it.fp }
  // What each covered row's stream reads through the overlay, for the session record's key check.
  val currentLiteralReads: Map<String, String> = declsPerManifest.flatten()
    .mapNotNull { d -> d.literalReads?.let { d.key to iosLiteralReadsDigest(it) } }
    .toMap()
  // The session overlay, computed before the gate because what the device already runs must be able to
  // withhold a declaration, not merely explain a refusal afterwards. A save with no session record opens
  // no socket here ([iosSessionLiveDecls] returns empty first). The kill switch is checked before the
  // record is read; `false` gives an empty set, which withholds nothing.
  val sessionRecord = if (iosSessionOverlayEnabled()) readIosSessionInstalls(documents.absolutePath) else null
  val sessionLive: Set<String> = if (sessionRecord == null) {
    emptySet()
  } else {
    iosSessionLiveDecls(
      record = sessionRecord,
      current = currentFingerprints,
      liveImageId = expectedImageId,
      liveContainerStamp = iosContainerLaunchStamp(documents),
      health = { sessionLedger(port) },
      recarryChangedAdditions = iosDeltaAdditionRecarryEnabled(),
      currentLiteralReads = currentLiteralReads,
    )
  }
  val gate = fastReloadGate(
    // The union of every module's declarations; without the dependency manifests a changed dependency
    // composable would be in neither `current` nor `baseline` and pass vacuously.
    current = declsPerManifest.flatten(),
    baseline = baselineFingerprints,
    adapterEligible = adapterEligible,
    // The signature half of the same shards; without it a default-only edit would push an unchanged
    // body and report `1 update(s)`.
    baselineSignatures = baselineSignatures,
    sessionLive = sessionLive,
    baselineCopies = baselineCopyRows,
    // Only where the audit below holds the push to the ids the running app registered.
    admitPrivate = addedPrivate && residentDeltaOnly && residentInstantIds != null,
    baselineCallers = baselineCallerRows,
  )
  // Reported only where it decided something; beside a refusal it would read as why the push went ahead.
  if (gate.allowed && gate.admittedPrivate.isNotEmpty()) {
    note(
      IOS_DIAGNOSTIC_NOTE_HEAD + "${namedOrSummarised(gate.admittedPrivate)} " +
        "${if (gate.admittedPrivate.size == 1) "is a private declaration" else "are private declarations"} this save " +
        "added or removed; the bodies that reference them carry the change, so they do not hold the instant push back",
    )
  }
  // A resident save the gate keeps off the instant push goes to the delta with no line of its own, so
  // say what held it back.
  if (residentDeltaOnly && residentInstantIds != null && !gate.allowed) {
    note(
      IOS_DIAGNOSTIC_NOTE_HEAD + "this resident save's instant push is refused by the gate on " +
        "${namedOrSummarised(gate.offending)}, so it rides the reload delta",
    )
  }
  // Before the allowed/refused split: the overlay can change either outcome, and a witness on only one
  // of them could not say whether the overlay did anything.
  if (gate.withheldBySession.isNotEmpty()) {
    note(IOS_DIAGNOSTIC_NOTE_HEAD + iosSessionWithheldNote(gate.withheldBySession))
  }
  if (zeroUpdateOnly && !(gate.allowed && gate.changedReloadable.isEmpty() && declsPerManifest.any { it.isNotEmpty() })) {
    return OpStreamPushResult.NotApplicable(
      when {
        !gate.allowed -> fastGateRefusalReason(gate)
        gate.changedReloadable.isNotEmpty() ->
          "the app's reload baseline differs from the installed build in ${namedOrSummarised(gate.changedReloadable)}"
        else -> "no manifest carries a declaration census to read the revert from"
      },
    )
  }
  val residentInstantEdit = residentDeltaOnly && gate.changedReloadable.isNotEmpty()
  if (!gate.allowed || (residentInstantEdit && residentInstantIds == null)) {
    // The one place a delta candidate is created. The manifests are known present, parseable,
    // unambiguous and not positively out of date, and the gate has named which declarations moved.
    // Carrying it on the refusal keeps the delta tier from shipping on a refusal about the evidence
    // rather than the edit. The session overlay (`alreadyLive`) is read here, where its fingerprints are;
    // an empty answer changes nothing.
    val candidate = iosDeltaCandidateFor(
      gate = gate,
      adapterEligible = adapterEligible,
      fingerprints = currentFingerprints,
      alreadyLive = sessionLive,
      // `promotionLostSince` reads an absent set on either side as "lost nothing", so an older module or
      // shard routes as before.
      promotionLost = promotionLostSince(baselinePromotion, currentPromotion),
      earlyReturnCallers = earlyReturnCallers,
    )
    // The allow path below asks the device for installs this build no longer sends; a refusal returns
    // before it, and a delta installs only what it carries, so the same check runs here with the
    // delta's carry as the accounted set.
    val declared = declsPerManifest.flatMapTo(HashSet()) { decls -> decls.map { it.key } }
    val stale = iosUnaccountedInstallKeys(
      live = installedBlocks(port),
      remembered = readIosInstalledBlocks(documents.absolutePath, expectedImageId).filterTo(LinkedHashSet()) { it in declared },
      changedReloadable = candidate.modified.toSet(),
      nameOfFunKey = declsPerManifest.flatten().associate { declKeyToFunKey(it.key) to it.key }::get,
      sessionLive = sessionLive,
    )
    return OpStreamPushResult.NotApplicable(
      if (gate.allowed) "a resident save rides the reload delta" else fastGateRefusalReason(gate),
      deltaCandidate = candidate.copy(
        staleInstalls = stale.toList(),
        // Read only when something is stale: the files whose literal patches go back with those blocks.
        staleLiteralKeys = if (stale.isEmpty()) {
          emptyList()
        } else {
          iosLiteralKeysOfSources(
            manifests.mapNotNull { it.file.parentFile?.let { dir -> iosLiteralKeysDir(dir, literalKeysScope) } },
            declsPerManifest.flatten().filter { it.key in stale }.mapNotNull { it.source },
          )
        },
        sourceOf = declsPerManifest.flatten().mapNotNull { d -> d.source?.let { d.key to it } }.toMap(),
        literalKeyDirs = manifests.mapNotNull { it.file.parentFile?.let { dir -> iosLiteralKeysDir(dir, literalKeysScope) } },
      ),
      instantAllowed = gate.allowed,
    )
  }
  // Past the gate on the instant push's account: unless this save returns `Applied`, the caller asks
  // again for the delta.
  if (residentInstantEdit) residentInstantTried()

  // The changed-only filter applies only when the manifests carry `reloadableDecls`: an older manifest
  // has no declaration list, its gate ran on an empty `current`, and its model is push-everything;
  // filtering by an empty changed set would push nothing. (An op-stream element this host cannot map is
  // a refusal, not a skip; see [OpStreamManifestException].)
  val gateHasDecls = declsPerManifest.any { it.isNotEmpty() }

  // The second term of the device's state. The device runs `baseline + every block pushed into it`, so
  // a revert can make the manifest match the baseline while the screen keeps the abandoned edit. These
  // values are what this host installed here ([readIosInstalledBlocks], image-scoped) and the names for
  // the funKeys the app can only number; see [iosUnaccountedInstallRefusalOrNull].
  //
  // The record is per app container, but this task is per module: its manifest set is its own module
  // plus its dependencies, never the modules that depend on it. So only the keys this task's manifests
  // declare ([accountableInstalls]) may have their absence from `changedReloadable` read as a revert;
  // otherwise a key pushed by a downstream module's task would read as reverted on every switch.
  // `changedReloadable` is measured against the baseline and the manifest set is transitively closed,
  // so every accountable key still edited is in it on every save. (A sibling module in another graph is
  // not covered and fails open.) Manifests without a declaration list declare nothing.
  val installedMemoKey = documents.absolutePath
  val rememberedInstalls = readIosInstalledBlocks(installedMemoKey, expectedImageId)
  val changedReloadableKeys: Set<String> =
    if (gateHasDecls) gate.changedReloadable.toSet() else emptySet()
  // Walked only when there is something to filter, so an empty record costs nothing at all.
  val declaredKeys: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
    declsPerManifest.flatMapTo(HashSet()) { decls -> decls.map { it.key } }
  }
  val accountableInstalls: Set<String> = if (rememberedInstalls.isEmpty()) {
    emptySet()
  } else {
    rememberedInstalls.filterTo(LinkedHashSet()) { it in declaredKeys }
  }
  val declKeyByFunKey: Map<Int, String> by lazy(LazyThreadSafetyMode.NONE) {
    declsPerManifest.flatten().associate { declKeyToFunKey(it.key) to it.key }
  }
  // A no-op edit (the gate allowed and nothing reloadable changed: a comment, whitespace, a re-run) is
  // already live, so it is `Applied` without a socket round trip, not a full warm restart.
  //
  // Unless a prior full delivery to this simulator is still recorded unconsumed
  // ([BASELINE_UNCONSUMED_SUFFIX]): then "nothing changed" is measured against a baseline the device
  // never loaded, so refuse ([IOS_UNCONSUMED_RETRY_REASON]); the full task re-delivers and the fast task
  // falls back. A changed reloadable edit is not blocked by the record: the socket must keep working on
  // a container-less app.
  if (gateHasDecls && gate.changedReloadable.isEmpty()) {
    // The evidence bar for a zero-update success: it pushes nothing, so only the manifest backs the
    // claim, which is legal only when every manifest provably comes from a compile that saw the code on
    // disk.
    val unproven = manifests.indices.firstOrNull { provenance[it] !is ManifestProvenance.Current }
    if (unproven != null) {
      return OpStreamPushResult.NotApplicable(
        "cannot prove your edit was compiled: ${manifests[unproven].file.name} carries no build stamp " +
          "(rebuild once)",
      )
    }
    // The contradiction: the IDE named changed files this module set compiles, yet no declaration
    // changed. Refuse rather than side with the claim that has no evidence. Only paths the stamps list
    // count, so an edit to a source this iOS compile never reads (an `androidMain` file) does not force a
    // warm restart.
    val compiledSources = stamps.flatMapTo(HashSet()) { stamp -> stamp?.sources.orEmpty().map { it.path } }
    val contradicting = changedSourcePaths.filter { it in compiledSources }
    if (contradicting.isNotEmpty()) {
      return OpStreamPushResult.NotApplicable(
        "the edited file(s) produced no instant-reloadable change: " +
          namedOrSummarised(contradicting.map { File(it).name }),
      )
    }
    val unconsumedDeliveryPending = baselineShards.any { shard ->
      deliveryUnconsumedForSim(
        File(shard.parentFile, "${shard.name}$BASELINE_UNCONSUMED_SUFFIX")
          .takeIf { it.isFile }
          ?.let { runCatching { it.readText() }.getOrNull() },
        udid,
      )
    }
    if (unconsumedDeliveryPending) {
      return OpStreamPushResult.NotApplicable(IOS_UNCONSUMED_RETRY_REASON)
    }
    // Contact. Everything above is filesystem evidence, and `Documents/hotswan_v2_port` outlives the
    // process that wrote it, so without this the branch could report "reloaded instantly" over a closed or
    // replaced app. [iosZeroUpdateRefusalOrNull] gives it the wire evidence the pushing paths carry
    // ([iosImageMismatchOrNull]).
    val probe = instantProbe(port)
    iosZeroUpdateRefusalOrNull(expectedImageId, probe)?.let {
      // Read the probe's flag rather than infer from the prose: `!reachable` is silence (possibly a
      // simulator that is no longer running), while a wrong-image refusal is a live app that answered.
      return OpStreamPushResult.NotApplicable(it, appUnreachable = !probe.reachable)
    }
    // The revert. Contact is proven and the right image answered, so the last thing that can make
    // "nothing to send" false is the device holding a block this build is not sending. After the contact
    // check on purpose: a dead app must be reported as dead, not as a stale install.
    //
    // The `0x13` read is unconditional: with `changedReloadable == ∅` the host record alone can never
    // decide (an empty record cannot tell "nothing installed" from "this daemon restarted since", and a
    // non-empty one needs the app's zero to fail open after a relaunch). It is one cheap round trip, kept
    // in a local so the drop decision below reads the same answer.
    val deviceInstalled = installedBlocks(port)
    iosUnaccountedInstallRefusalOrNull(
      live = deviceInstalled,
      remembered = accountableInstalls,
      changedReloadable = emptySet(),
      nameOfFunKey = declKeyByFunKey::get,
      sessionLive = sessionLive,
    )?.let { refusal ->
      // The device can settle the revert itself: drop the blocks this build no longer sends and keep the
      // process, its state and its delta tier. Only a reply whose complete registry proves the app now runs
      // this source may skip the full reload; anything less keeps the refusal below.
      val unaccounted = iosUnaccountedInstallKeys(
        deviceInstalled,
        accountableInstalls,
        emptySet(),
        declKeyByFunKey::get,
        sessionLive,
      )
      iosSettleRevertByUninstall(
        port = port,
        expectedImageId = expectedImageId,
        unaccounted = unaccounted,
        nameOfFunKey = declKeyByFunKey::get,
        accounted = { it in sessionLive },
        uninstall = uninstall,
        note = note,
        // The files of what goes back, not only its bodies: at this no-op every declaration the gate read
        // equals its baseline or runs as installed, so every literal stamped in those files is its default.
        literalKeys = iosLiteralKeysOfSources(
          manifests.mapNotNull { it.file.parentFile?.let { dir -> iosLiteralKeysDir(dir, literalKeysScope) } },
          declsPerManifest.flatten().filter { it.key in unaccounted }.mapNotNull { it.source },
        ),
      )?.let { settled ->
        forgetIosUninstalledBlocks(installedMemoKey, settled.retired)
        // Silent when nothing moved: the stats history keeps naming a key already put back, so a later
        // no-op save re-asks, finds it gone, and has nothing to report.
        if (settled.uninstalled.isNotEmpty()) note(IOS_DIAGNOSTIC_NOTE_HEAD + iosUninstallNote(settled))
        return OpStreamPushResult.Applied(
          installedCount = settled.uninstalled.size,
          port = port,
          pushedCount = settled.uninstalled.size,
          settledByUninstall = settled.uninstalled.isNotEmpty(),
        )
      }
      // The record has bought the full reload it existed for. Dropping it bounds a stale record to one
      // slow reload: the fall-back re-delivers, the app comes back with an empty registry, and the next
      // save is the quiet fast path again.
      forgetIosInstalledBlocks(installedMemoKey)
      return OpStreamPushResult.NotApplicable(refusal)
    }
    // Passing has three meanings, and only two license dropping the record: the app counted nothing
    // installed; this host installed nothing; or this task is not accountable for what is installed (the
    // record is per app container, accountability is per module). Dropping it in the third case would
    // wipe another module's evidence, so a later revert there could slip through green. The second
    // disjunct is true in every single-module project; with the session overlay this path is reachable,
    // and dropping the record there would make the overlay work once per session. The first disjunct
    // stays unconditional: the device's own zero proves the record describes a dead process.
    if (deviceInstalled?.distinctKeys == 0 ||
      (rememberedInstalls == accountableInstalls && accountableInstalls.none { it in sessionLive })
    ) {
      forgetIosInstalledBlocks(installedMemoKey)
    }
    // Nothing installed to settle, yet the app may hold literal patches: a literal-only save reaches here
    // whenever the literal path declines it (no IDE baseline after a restart, an unvouched compile). A
    // relaunched app holds none, so only a proven no-op asks.
    val literalPatchesDropped = if (runningAppProven) {
      iosDropNoOpLiteralPatches(port, expectedImageId, installedSidecars, uninstall, ::readSourceTextOrNull, note)
    } else {
      0
    }
    return OpStreamPushResult.Applied(
      installedCount = 0,
      port = port,
      pushedCount = 0,
      noOpProven = runningAppProven,
      literalPatchesDropped = literalPatchesDropped,
    )
  }
  // The partial revert, which never reaches the zero-update branch: undo one of two edits and the gate
  // still has something to push, so the save would report `1 update(s)` while the undone key's block
  // stays installed. Refuse when the new manifest drops a key that is currently installed.
  //
  // The read is spent only in the two states where the app's answer could change the outcome:
  //  - [accountableInstalls] names a key this build is not re-sending: the revert. `changedReloadable`
  //    is measured against the install-time baseline, so a key still edited is in it on every save, and
  //    an ordinary edit loop keeps `accountable ⊆ changed` and opens no second socket;
  //  - the record is empty and cannot speak (a Gradle daemon restarted since the install). One round trip
  //    per daemon per container; the push below writes the record.
  //
  // Contact before the record may speak, as above: `installedBlocks` is the first wire contact here, and
  // a dead app answers null, after which the host record would claim the app is still running without
  // setting `appUnreachable`. A reply is contact, so only an unanswered read pays for the probe; silence
  // falls through to the push, whose own failure carries the flag and the named remedy.
  if (accountableInstalls.any { it !in changedReloadableKeys && it !in sessionLive } ||
    rememberedInstalls.isEmpty()
  ) {
    val live = installedBlocks(port)
    if (live != null || instantProbe(port).reachable) {
      val refusal = iosUnaccountedInstallRefusalOrNull(
        live = live,
        remembered = accountableInstalls,
        changedReloadable = changedReloadableKeys,
        nameOfFunKey = declKeyByFunKey::get,
        sessionLive = sessionLive,
      )
      // The stats frame keeps naming a key an earlier save already put back (its counters only grow), so
      // the complete registry answers for those keys: the push goes on only when none of them is running.
      val stale = refusal?.let {
        iosUnaccountedInstallKeys(live, accountableInstalls, changedReloadableKeys, declKeyByFunKey::get, sessionLive)
      }
      if (stale != null && iosStillRunning(port, expectedImageId, stale, uninstall)?.isEmpty() == true) {
        forgetIosUninstalledBlocks(installedMemoKey, stale)
      } else {
        // The app confirmed the blocks (this refusal buys the full reload that removes them) or answered
        // that its registry is empty (it restarted). Both retire the record. Not retired when the device
        // was silent: nothing was proven.
        forgetIosInstalledBlocks(installedMemoKey)
        if (refusal != null) return OpStreamPushResult.NotApplicable(refusal)
      }
    }
  }

  val request = try {
    // Carry only the gate's changed-reloadable streams (see [buildOpStreamReloadRequest]'s
    // `includeFunKeys` for why this survives a relaunch).
    buildOpStreamReloadRequest(
      manifests.map { it.json },
      buildId,
      pluginVersion,
      // Name the image this push is meant for, so the device refuses a push that reached a superseded
      // image (`OpStreamReloadHandler.refuseIfNotThisImage`) instead of installing into an unseen registry.
      expectedImageId = expectedImageId,
      includeFunKeys = if (gateHasDecls) {
        gate.changedReloadable.mapTo(HashSet()) { declKeyToFunKey(it) }
      } else {
        null // a manifest without reloadableDecls: every covered stream
      },
    )
  } catch (e: OpStreamManifestException) {
    return OpStreamPushResult.NotApplicable("edit not supported by instant reload: ${e.message}")
  } catch (@Suppress("SwallowedException") e: Exception) {
    return OpStreamPushResult.NotApplicable("no instant-reload data (build the app once)")
  } ?: run {
    // A null request with a non-empty changed set means the changed declarations have no streams in the
    // manifest (a producer/gate disagreement): refuse with the same wording as the check below, never the
    // misleading "no manifest".
    if (gateHasDecls && gate.changedReloadable.isNotEmpty()) {
      val named = gate.changedReloadable.sorted().take(6)
      return OpStreamPushResult.NotApplicable("edited composable is not instant-reloadable: $named")
    }
    return OpStreamPushResult.NotApplicable("no instant-reload data (build the app once)")
  }

  // The device's own install check, against the installed registry, before anything is sent; a declined
  // walk is unchecked, so it declines the push too. Before the audit below, whose "parity broken" warning
  // would be false for an id the unit's registrar added since the install (the delta carries it).
  if (residentInstantEdit && residentInstantIds != null) {
    val installed = OpStreamIdParityAudit.auditStreams(request.streams, residentInstantIds)
    if (!installed.isClean) {
      return OpStreamPushResult.NotApplicable(iosResidentUnregisteredReason(installed))
    }
  }

  // The false-covered audit: every id in the request must be one some registrar registered, or the
  // device rejects that stream while the push reports success. Reported, never fatal: the device's
  // install-count shortfall remains the authority on what landed, and refusing a whole push over a
  // diagnostic would turn a partial reload into none ([OpStreamIdParityAudit]). The registered union is
  // read beside each manifest ([EXIT_REGISTRY_IDS_FILE_NAME]), so it spans this module and its
  // dependencies; a partial union would fabricate divergences for cross-module ids.
  val registeredIds: Set<Int> = manifests.flatMapTo(LinkedHashSet()) { source ->
    source.file.parentFile
      ?.let { File(it, EXIT_REGISTRY_IDS_FILE_NAME) }
      ?.takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.let { parseRegisteredIds(it) }
      ?: emptySet()
  }
  // An empty union means the sidecars were absent or unreadable ("cannot audit"), not "nothing is
  // registered"; auditing against it would report every id as broken.
  if (registeredIds.isNotEmpty()) {
    val parity = OpStreamIdParityAudit.auditStreams(request.streams, registeredIds)
    // The `hotswan-ios: note` head makes the note reach the IDE's tool window, and
    // `resolveIosGradleFailureReason` excludes it so a note is never taken for the failure reason.
    OpStreamIdParityAudit.messageFor(parity.audit)?.let { note("$IOS_DIAGNOSTIC_NOTE_HEAD$it") }
    // A declined stream is unchecked, not verified, so say so rather than report a clean result.
    parity.declinedNoteOrNull()?.let { note("$IOS_DIAGNOSTIC_NOTE_HEAD$it") }
  }

  // 2c. The gate's positive obligation: the changed socket-reloadable declarations are the edits this
  // push must deliver. `funKey == declKey.hashCode()` ([declKeyToFunKey]), so the gate's string keys and
  // the wire's integer keys are the same identity.
  val declNames: Map<Int, String> =
    declsPerManifest.flatten().associate { declKeyToFunKey(it.key) to it.key }
  val requiredFunKeys: Set<Int> = gate.changedReloadable.mapTo(LinkedHashSet(), ::declKeyToFunKey)
  // A changed reloadable declaration whose op-stream is not in the request would be a silent stale the
  // device could never report. `covered ∧ adapterEligible` should imply the producer emitted it, so this
  // only fires on a producer/gate disagreement.
  val missingFromPush = requiredFunKeys.filter { it !in request.streams }
  if (missingFromPush.isNotEmpty()) {
    val named = missingFromPush.map { declNames[it] ?: "funKey=$it" }.sorted().take(6)
    return OpStreamPushResult.NotApplicable("edited composable is not instant-reloadable: $named")
  }

  // 3. Push over the socket; any I/O failure degrades to a fall-back, never an exception.
  val sentAtUnixMs = clock()
  val push = runCatching {
    stages.time(IosStage.PUSH) {
      sendOpStreamReload(
        request = request,
        port = port,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        requiredFunKeys = requiredFunKeys,
        nameOf = declNames::get,
      )
    }
    // A throw from connect, write or read means nothing came back: silence the caller may re-ask the
    // simulator about (see [NotApplicable.appUnreachable]).
  }.getOrElse {
    OpStreamPushResult.NotApplicable(
      "unreachable: ${it.message ?: it.javaClass.simpleName}",
      appUnreachable = true,
    )
  }
  if (push !is OpStreamPushResult.Applied) return push

  // 4. The ledger read. `Applied` means the device installed the streams, not that they survived: a
  // post-settle state-safety revert and a contained reload-attributed crash are recorded only in the
  // health ledger, after the `Ok`. A revert becomes `Failed` (routing to the full reload) and a
  // containment becomes a note. An unreachable or older device yields [IosHealthVerdict.Silent].
  //
  // The read must follow the composition's judgement of the push: the gate the install armed writes its
  // revert on the recomposition that runs the new body. The render confirm, asked first and capped at
  // [IOS_HEALTH_SETTLE_MS], returns once every gate this push armed is consumed ([iosGatesJudged]); an
  // answer that cannot say so (an older runtime, nothing armed, a gate still pending) waits out the rest
  // of the settle.
  val settleStartNs = System.nanoTime()
  val settleAnswer = if (settleByConfirm) {
    runCatching { stages.time(IosStage.CONFIRM) { renderConfirm(port, IOS_HEALTH_SETTLE_MS) } }.getOrNull()
  } else {
    null
  }
  val judged = iosGatesJudged(settleAnswer)
  val ledgerSettleMs = if (judged) {
    0L
  } else {
    (IOS_HEALTH_SETTLE_MS - (System.nanoTime() - settleStartNs) / 1_000_000L).coerceIn(0L, IOS_HEALTH_SETTLE_MS)
  }
  val health = runCatching { stages.time(IosStage.SETTLE) { reloadHealth(port, ledgerSettleMs) } }.getOrNull()
  takeIosLateContainmentNote(documents, health, sentAtUnixMs)?.let { note(IOS_DIAGNOSTIC_NOTE_HEAD + it) }
  // A stop this push's own throw caused stands (a full reload would run the same throw again) and is
  // reported with the render check, as on the delta arm.
  val stoppedByThisPush = iosCompositionStopped(health, sentAtUnixMs)?.let { stopped ->
    if (!stopped.byThisPush) return OpStreamPushResult.Failed(stopped.message)
    stopped.message
  }
  // 5. The proof point, and the only writer of the installed-block record. `Applied` survived
  //    [verifyPushLanded] and the ledger did not report a discarded install, so these declarations now run
  //    on screen and only a full reload can take them off. The image comes from the reply's ledger (the
  //    port file's only if the runtime answered nothing). The record carries the whole obligation rather
  //    than the install count: over-recording costs one slow reload, under-recording a silent stale.
  //    [IosHealthVerdict.Reverted] must not record.
  val recordInstalledBlocks = {
    keepIosInstalledBlocks(
      installedMemoKey,
      health?.imageId ?: expectedImageId,
      changedReloadableKeys,
      // The session half of the same proof, at the fingerprints these streams were built from. It lets a
      // later save carry less, so it demands the image token, the app's launch stamp and an answered
      // health ledger. [verifyPushLanded] already made a per-key statement about [changedReloadableKeys],
      // so the keys recorded are ones the device said it installed.
      session = iosSessionInstallsOrNull(
        imageId = expectedImageId,
        containerStamp = iosContainerLaunchStamp(documents),
        health = health,
        keys = changedReloadableKeys,
        fingerprints = currentFingerprints,
        literalReads = currentLiteralReads,
      ),
    )
  }
  // 4b. The render confirm: `Applied` plus a clean ledger says the runtime took the code; this asks
  //     whether the composition ran it. On the happy path the settle ask above already holds the answer
  //     (a settled record no longer changes), so it is reused. A diagnostic only: it never changes the
  //     route, and a `Reverted` ledger verdict still becomes the full reload. Not asked on the revert
  //     path, which is already becoming a `Failed`.
  val healthVerdict = iosHealthVerdict(health, sentAtUnixMs)
  val rendered = when {
    healthVerdict is IosHealthVerdict.Reverted -> null
    judged -> settleAnswer
    // Timed under its own key, never [IosStage.SETTLE] and never untimed; see [IosStage.CONFIRM].
    else -> runCatching { stages.time(IosStage.CONFIRM) { renderConfirm(port, IOS_RENDER_CONFIRM_WAIT_MS) } }.getOrNull()
  }
  // A revert the report saw becomes `Failed`, as a ledger revert does, regardless of which side of the
  // settle the gate ran. The ledger is read again for the reason, which names the key. (A ledger that
  // already said `Reverted` asked no report.)
  if (iosRenderVerdict(rendered) is IosRenderVerdict.Reverted) {
    val again = runCatching { reloadHealth(port, 0L) }.getOrNull()
    return OpStreamPushResult.Failed(
      (iosHealthVerdict(again, sentAtUnixMs) as? IosHealthVerdict.Reverted)?.reason ?: iosReportedRevertReason(rendered),
    )
  }
  val confirmed = push.copy(
    installedSources = installedSourcesOf(request.streams.keys, push.incidentallyRejected, declsPerManifest.flatten()),
    literalState = iosLiteralStateOf(
      pushed = request.streams.keys,
      rejected = push.incidentallyRejected,
      decls = declsPerManifest.flatten(),
      sessionStreams = sessionLive.filterTo(HashSet()) { sessionRecord?.literalReads?.containsKey(it) == true },
      literalKeyDirs = manifests.mapNotNull { it.file.parentFile?.let { dir -> iosLiteralKeysDir(dir, literalKeysScope) } },
    ),
    renderConfirm = rendered,
    stateResetNote = iosStateResetNote(health, sentAtUnixMs),
    unsaveableStateNote = iosUnsaveableStateNote(health),
    compositionStoppedNote = stoppedByThisPush,
  )
  return when (healthVerdict) {
    is IosHealthVerdict.Reverted -> OpStreamPushResult.Failed(healthVerdict.reason)
    is IosHealthVerdict.Contained ->
      confirmed.also {
        recordInstalledBlocks()
        note(IOS_DIAGNOSTIC_NOTE_HEAD + healthVerdict.note)
      }
    // Both quiet arms do the same to the outcome; they are separate so "the device is unreachable" stays
    // distinguishable from "the device is fine".
    is IosHealthVerdict.Clean -> confirmed.also { recordInstalledBlocks() }
    is IosHealthVerdict.Inconclusive -> confirmed.also { recordInstalledBlocks() }
    is IosHealthVerdict.Silent -> confirmed.also { recordInstalledBlocks() }
  }
}

/**
 * What a live probe of the app's reload port found, for the one success path that pushes nothing.
 *
 * @property reachable something accepted a TCP connection on that port.
 * @property imageId the image the app's health reply names, or null (an older runtime, an app without an
 *   identity, or an unreachable port).
 */
internal data class IosInstantProbe(val reachable: Boolean, val imageId: String?)

/**
 * The zero-update path's device contact: asks the app's health endpoint who it is, or at least whether
 * something is listening. `settleMs = 0`: this path performed no reload, so there is nothing to settle,
 * and it must add no latency to an instant outcome.
 */
internal fun probeIosInstantPath(port: Int): IosInstantProbe {
  pollIosReloadHealth(port, settleMs = 0)?.let { return IosInstantProbe(reachable = true, imageId = it.imageId) }
  val listening = try {
    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 400) }
    true
  } catch (@Suppress("SwallowedException") e: Exception) {
    false
  }
  return IosInstantProbe(reachable = listening, imageId = null)
}

// What is already installed on the device: the second term. The device runs
// `baseline + every op-stream block pushed into this app image`, and an installed block stays until it is
// uninstalled or the image goes away, so after a revert the manifest can match the baseline while the
// screen keeps the abandoned edit.
//
// The app publishes the missing term: `IosReloadStatsRecorder.recordInstalled(funKey)` is the last
// statement of `HotSwanBlocks.commitBlock`, shared by both writers, and the `0x13`/`0x14` stats frame
// carries `installedStreams`/`installedKeys`/`installedTopN`. `reloadGeneration` is not this signal: the
// warm-restart root restore also bumps it, so a fresh image with an empty registry reports generation 1.
// The counters are per app image, so a relaunched app and every fresh reload image start at zero.

/**
 * What the app's `0x13` stats reply says about op-stream blocks installed in the image that answered.
 *
 * @property installedStreams accepted installs since this image loaded, cumulative. Zero is the
 *   load-bearing value: the app's own proof that nothing is installed.
 * @property distinctKeys how many distinct funKeys those installs covered (`installedKeys`).
 * @property topFunKeys the funKeys the reply named, truncated at the device's `INSTALLED_TOP_N` (10), so
 *   `topFunKeys.size < distinctKeys` means there are more. Each one named is a block the app runs; the
 *   truncation only limits what the list can prove absent, which is why
 *   [iosUnaccountedInstallRefusalOrNull] treats the unnamed count separately.
 */
internal data class IosInstalledBlocks(
  val installedStreams: Long,
  val distinctKeys: Int,
  val topFunKeys: List<Int> = emptyList(),
)

/**
 * Parses a `0x14` stats payload into [IosInstalledBlocks], or null when it does not carry this fact.
 * `installedStreams` must be present (as [parseIosReloadHealth] requires `containedCount`): defaulting
 * it to `0` would turn "cannot tell" into "nothing installed", a fabricated all-clear. Absent means
 * unknown, and the caller falls back to the host-side record. A runtime that predates `0x13` replies
 * `0x1C` instead, which [pollIosInstalledBlocks] rejects by type byte.
 */
internal fun parseIosInstalledBlocks(json: String): IosInstalledBlocks? {
  val obj = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return null
  val installedStreams = (obj["installedStreams"] as? Number)?.toLong() ?: return null
  val distinctKeys = (obj["installedKeys"] as? Number)?.toInt() ?: 0
  val topFunKeys = (obj["installedTopN"] as? List<*>).orEmpty()
    .mapNotNull { ((it as? Map<*, *>)?.get("funKey") as? Number)?.toInt() }
  return IosInstalledBlocks(installedStreams, distinctKeys, topFunKeys)
}

/**
 * Asks `127.0.0.1:[port]` what it holds installed (`0x13` → `0x14`), or null. Never throws. Like
 * [pollIosReloadHealth], an unreachable, older or foreign server yields null, which callers must read
 * as unknown, never "nothing installed". No settle sleep: the counter is final when the `0x1C` reply
 * leaves the device.
 */
internal fun pollIosInstalledBlocks(
  port: Int,
  connectTimeoutMs: Int = 400,
  readTimeoutMs: Int = 700,
): IosInstalledBlocks? = try {
  Socket().use { socket ->
    socket.tcpNoDelay = true
    socket.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
    socket.soTimeout = readTimeoutMs
    socket.getOutputStream().apply {
      write(byteArrayOf(Protocol.FRAME_TYPE_STATS_REQUEST, 0, 0, 0, 0))
      flush()
    }
    val input = DataInputStream(socket.getInputStream())
    if (input.readByte() != Protocol.FRAME_TYPE_STATS_RESPONSE) {
      null
    } else {
      val size = input.readInt()
      if (size !in 0..IOS_HEALTH_MAX_RESPONSE_BYTES) {
        null
      } else {
        parseIosInstalledBlocks(String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8))
      }
    }
  }
} catch (@Suppress("SwallowedException") e: Exception) {
  null
}

/**
 * Whether the app runs an op-stream block this reload is not re-delivering: the refusal reason, or null
 * to let the reload stand.
 *
 * [changedReloadable] is every declaration whose fingerprint differs from the install-time baseline and
 * that this reload pushes. The gate diffs against the baseline, not the previous save, so a still-edited
 * declaration is in it on every save, and `installed − changedReloadable` is non-empty only for an
 * installed block whose source went back to the baseline: a revert, whole or partial. That holds only
 * for keys the caller can account for: a task sees its own module and its dependencies, never the
 * modules that depend on it, so [remembered] must already be restricted to keys this manifest set
 * declares (`accountableInstalls` at the call sites); [nameOfFunKey] can only name such keys.
 *
 * Two witnesses:
 *  1. [live], the app's own count, authoritative in both directions: `distinctKeys == 0` proves no
 *     block survives in the answering image (a relaunch, a fresh warm-restart image), so it fails open.
 *     Its key list is truncated at the top 10, so it can prove a key present but never absent.
 *  2. [remembered], what this host pushed and this build can account for; it names declarations the
 *     app can only number, and still answers when the runtime is too old for the counters.
 *
 * A device reporting installed blocks that neither witness can name refuses only when nothing is being
 * sent and the device withheld keys (`topFunKeys.size < distinctKeys`, or a count with no list): a
 * zero-update asserts every declaration equals the baseline. When the device named them all and none is
 * nameable here, they belong to other modules, whose own tasks handle their reverts.
 *
 * One over-refusal: the device's counters never go down, so a key the device itself reverted still
 * counts. That needs the revert to arrive after the settle and costs one full reload, never a wrong
 * screen.
 */
internal fun iosUnaccountedInstallRefusalOrNull(
  live: IosInstalledBlocks?,
  remembered: Set<String>,
  changedReloadable: Set<String>,
  nameOfFunKey: (Int) -> String?,
  /**
   * Declarations the device has attested it runs at exactly this compile's fingerprint
   * ([iosSessionLiveDecls]): accounted for, though not re-sent. Applied inside the function because the
   * second filter below runs over keys the app itself names, which a session-live key always is. Not to
   * be folded into [changedReloadable] by the caller: the zero-update site passes an empty set on
   * purpose, and a union would disarm the by-count arm.
   */
  sessionLive: Set<String> = emptySet(),
): String? {
  // The app's own zero outranks everything this host remembers (witness 1).
  if (live != null && live.distinctKeys == 0) return null

  val unaccounted = iosUnaccountedInstallKeys(live, remembered, changedReloadable, nameOfFunKey, sessionLive)
  if (unaccounted.isNotEmpty()) {
    return "$IOS_STALE_INSTALL_REASON_HEAD ${namedOrSummarised(unaccounted)}. Instant reload can install " +
      "a block but cannot remove one, so reporting this build as up to date would have described the " +
      "code you just undid. " +
      "Doing the full reload instead, which puts the compiled body back on screen"
  }
  // The count the device withheld a name for, which only a zero-update decision can act on. A reply
  // that named every key it counted was fully weighed above; the rest belongs to other modules.
  if (changedReloadable.isEmpty() && live != null && live.topFunKeys.size < live.distinctKeys) {
    return "$IOS_STALE_INSTALL_REASON_HEAD ${live.distinctKeys} instant-reloaded composable(s) the app " +
      "still holds (${live.installedStreams} install(s) since it started), which this build is not " +
      "sending again. Instant reload can install a block but cannot remove one, so \"already up to " +
      "date\" would have described the code you just undid. Doing the full reload instead, which puts " +
      "the compiled body back on screen"
  }
  return null
}

/**
 * The declarations the device may still run a block for that this build does not account for: the
 * named half of [iosUnaccountedInstallRefusalOrNull], which the uninstall puts back.
 */
internal fun iosUnaccountedInstallKeys(
  live: IosInstalledBlocks?,
  remembered: Set<String>,
  changedReloadable: Set<String>,
  nameOfFunKey: (Int) -> String?,
  sessionLive: Set<String> = emptySet(),
): Set<String> {
  val unaccounted = LinkedHashSet<String>()
  // One predicate for both halves: accounted for when this build re-sends it, or when the device has
  // attested it already runs it at exactly this source.
  val accounted = { key: String -> key in changedReloadable || key in sessionLive }
  remembered.filterNotTo(unaccounted, accounted)
  // Every funKey the reply named is a block the app runs, truncated list or not: truncation withholds
  // keys, it does not cast doubt on the ones given.
  live?.topFunKeys?.mapNotNull(nameOfFunKey)?.filterNotTo(unaccounted, accounted)
  return unaccounted
}

/**
 * Opening of every [iosUnaccountedInstallRefusalOrNull] reason: a stable head so the IDE, tests and
 * readers can tell this refusal (the screen shows code no longer in the source) from the other
 * `instant reload not applicable (…)` causes.
 */
internal const val IOS_STALE_INSTALL_REASON_HEAD: String =
  "your source is back to what the app was built with, but the app is still running"

// The same second term, read in the other direction: above it refuses, the delta tier needs it to
// allow.
//
// The gate diffs against the shard the last full delivery promoted, and a fast leg never advances it
// (that would silent-stale after a relaunch), so within one launch the changed set only grows. The
// socket tier re-pushes all of it (`includeFunKeys`); the delta tier cannot, because its carried set is
// a compile argument derived per file before the compile, so `carried ⊇ modified` fails from the second
// save on. The fix is not to advance the baseline but to subtract what the answering process already
// runs at its current source, with the install-time fingerprint on the record and a device-attested
// install; the four admissions in [iosSessionLiveDecls] keep that true across relaunches, warm
// restarts and device reverts.

/**
 * Builds the session record for an install the device attested, or `null` (the safe direction, since
 * the record only ever lets a reload carry less). Each missing fact alone is disqualifying:
 *  - no image token: nothing could tell a later save the same Kotlin world still answers;
 *  - no container launch stamp (`Documents/`[HOTSWAN_CONTAINER_MARKER_NAME]): nothing could tell that
 *    the same process still runs, and a delta install is process-lifetime;
 *  - no health ledger ([health] `== null`): its cumulative `revertedCount` is the only channel on which
 *    the device reports discarding an installed block (`HotSwanBlocks.revertToBaseline` does not
 *    decrement the stats counters);
 *  - a health reply naming a different image than the port file;
 *  - no fingerprint for a key: such a key is left out rather than recorded at an unknown source.
 */
internal fun iosSessionInstallsOrNull(
  imageId: String?,
  containerStamp: Long,
  health: IosReloadHealth?,
  keys: Collection<String>,
  fingerprints: Map<String, String>,
  additions: Map<String, String> = emptyMap(),
  /** An instant push's [iosLiteralReadsDigest] per row; a delta's installs are compiled and pass none. */
  literalReads: Map<String, String> = emptyMap(),
): IosSessionInstalls? {
  if (imageId.isNullOrBlank() || containerStamp <= 0L || health == null) return null
  if (health.imageId != null && health.imageId != imageId) return null
  val installed = keys.mapNotNull { key -> fingerprints[key]?.let { key to it } }
  if (installed.isEmpty()) return null
  return IosSessionInstalls(
    imageId = imageId,
    containerStamp = containerStamp,
    revertedCount = health.revertedCount,
    fingerprints = installed.toMap(),
    carriedAdditions = additions,
    literalReads = installed.mapNotNull { (key, _) -> literalReads[key]?.let { key to it } }.toMap(),
  )
}

/**
 * The session overlay, on by default. With it off the gate gets an empty `sessionLive`: nothing is
 * withheld, a delta-installed declaration keeps counting as offending, and the session falls back to
 * the delta tier from the second save on. Kept reachable so its effect stays measurable.
 */
private const val IOS_SESSION_OVERLAY_ENABLED: Boolean = true

/** Test override for [IOS_SESSION_OVERLAY_ENABLED]. */
private const val IOS_SESSION_OVERLAY_PROPERTY: String = "hotswan.test.iosSessionOverlay"

/**
 * Whether a declaration a delta added is re-carried when it changes; on by default.
 * `-Dhotswan.test.iosDeltaAdditionRecarry=false` turns it off, which refuses those edits as "would
 * change nothing".
 */
internal fun iosDeltaAdditionRecarryEnabled(): Boolean =
  System.getProperty(IOS_DELTA_ADDITION_RECARRY_PROPERTY) != "false"

private const val IOS_DELTA_ADDITION_RECARRY_PROPERTY: String = "hotswan.test.iosDeltaAdditionRecarry"

internal fun iosSessionOverlayEnabled(): Boolean =
  when (System.getProperty(IOS_SESSION_OVERLAY_PROPERTY)) {
    "true" -> true
    "false" -> false
    else -> IOS_SESSION_OVERLAY_ENABLED
  }

/**
 * Which declarations this app process already runs at exactly the source this compile produced. Empty
 * whenever anything is unproven. Consumed by [iosDeltaRouteFor]'s coverage check and by the gate's
 * `sessionLive`, so every admission is fail-closed:
 *  1. the same app launch: [liveContainerStamp] equals the record's. The cold-launch reset deletes
 *     `Documents/`[HOTSWAN_CONTAINER_MARKER_NAME] and the container recreates it in `viewDidLoad`, which
 *     a reload never re-runs, so the stamp moves on a relaunch and nothing else. A relaunched app is back
 *     on the installed build, so delta-installed declarations must be carried again;
 *  2. the same Kotlin world: [liveImageId] and the health reply match the record's token, both present.
 *     A warm restart `dlopen`s a second image with its own `HotSwanBlocks` (and does not re-run
 *     `viewDidLoad`, so it moves the token, not the stamp);
 *  3. nothing discarded since: the device's cumulative `revertedCount` is unchanged. A block can be
 *     reverted saves later (`HotSwanBlocks.finishReloadGate` runs on the composable's next
 *     recomposition, and a compiled body can throw on first render), and any move discards the record;
 *  4. the same source: per key, the manifest's fp equals the fp installed.
 *
 * [health] is a supplier, invoked at most once and only after admissions 1, 2 and 4 found something a
 * subtraction could change, so a save without a usable record opens no socket.
 */
internal fun iosSessionLiveDecls(
  record: IosSessionInstalls?,
  current: Map<String, String>,
  liveImageId: String?,
  liveContainerStamp: Long,
  /** The re-carry switch, [iosDeltaAdditionRecarryEnabled]. Before [health], so trailing-lambda callers still bind it. */
  recarryChangedAdditions: Boolean = false,
  /**
   * Each row's [iosLiteralReadsDigest]. A stream the record installed is claimed only while its reads
   * match: its keys are offsets, so a line added above the body moves them without changing its
   * fingerprint.
   */
  currentLiteralReads: Map<String, String> = emptyMap(),
  health: () -> IosReloadHealth?,
): Set<String> {
  if (record == null) return emptySet()
  if (liveContainerStamp <= 0L || record.containerStamp != liveContainerStamp) return emptySet()
  if (liveImageId.isNullOrBlank() || record.imageId != liveImageId) return emptySet()
  // A declaration a delta added is reachable only through the bodies this record vouches for, bound to
  // the copy that delta carried. If it moved or vanished, those callers still run the old addition, so
  // vouching for any of them would withhold exactly what must be re-carried.
  if (recarryChangedAdditions && record.carriedAdditions.any { (key, fp) -> current[key] != fp }) return emptySet()
  val claimed = record.fingerprints
    .filterTo(LinkedHashMap()) { (key, fp) ->
      current[key] == fp && record.literalReads[key].let { it == null || it == currentLiteralReads[key] }
    }
    .keys
  if (claimed.isEmpty()) return emptySet()
  val ledger = health() ?: return emptySet()
  if (ledger.imageId != null && ledger.imageId != liveImageId) return emptySet()
  if (ledger.revertedCount != record.revertedCount) return emptySet()
  return claimed
}

/**
 * The app's launch stamp: the mtime of `Documents/`[HOTSWAN_CONTAINER_MARKER_NAME], or `0` when there
 * is none. The container's cold-launch reset deletes the marker and `viewDidLoad` recreates it, which a
 * reload never re-runs, so it moves once per launch. `0` means "cannot tell" and is refused wherever it
 * is read.
 */
internal fun iosContainerLaunchStamp(documents: File): Long =
  File(documents, HOTSWAN_CONTAINER_MARKER_NAME)
    .takeIf { it.isFile }
    ?.let { runCatching { it.lastModified() }.getOrNull() }
    ?.takeIf { it > 0L }
    ?: 0L

/**
 * The health ledger read for the session record's third admission, with no settle wait: nothing was
 * pushed on the path that asks, and the fields it reads are cumulative. `null` on any failure, so no
 * subtraction.
 */
internal fun pollIosSessionLedger(port: Int): IosReloadHealth? = pollIosReloadHealth(port, settleMs = 0)

/**
 * The evidence gate for the zero-update instant success, or null to let it stand.
 *
 * This is the one success path that returns before any socket contact: nothing changed, nothing is
 * pushed, and the user is told "reloaded instantly (0 update(s))". Every other success proves itself on
 * the wire. Two refusals:
 *  - nothing is listening: the port came from `Documents/hotswan_v2_port`, which outlives the process
 *    that wrote it, so a killed app looks healthy until someone connects;
 *  - a different image answered: the same comparison and fail-open rules as [iosImageMismatchOrNull].
 *
 * Fail-open on the token: a reachable app that reports no image keeps the success. The refusal is
 * `NotApplicable` rather than `Failed`: nothing was pushed and the build is fine, so the full reload
 * re-delivers.
 */
internal fun iosZeroUpdateRefusalOrNull(expectedImageId: String?, probe: IosInstantProbe): String? {
  if (!probe.reachable) {
    return "the app is not listening on the port its file names — it was closed or replaced since that " +
      "file was written, so \"already up to date\" could not be checked against anything"
  }
  // The comparison is shared with the push path; the wording is not, because this reason is rendered
  // inside `instant reload not applicable (…)` and that helper's closing sentence would repeat.
  iosImageMismatchOrNull(expectedImageId, probe.imageId) ?: return null
  return "the app is running image ${probe.imageId}, not the image its port file names " +
    "($expectedImageId) — a reload image is a complete second Kotlin world, so \"already up to date\" " +
    "would have described a composition that is not on screen"
}

/**
 * The host-side image-identity check: the refusal reason when the image that answered is demonstrably
 * not the one the port file named, else `null`.
 *
 * Only this host holds both tokens: the `image=` line of `Documents/hotswan_v2_port`
 * ([parseIosServerImage]) and the `Ok` trailer naming the image that replied. The device's
 * `ownershipVerdict` covers a superseded server still reading the current port file; it cannot cover the
 * reverse race, where the file this build read was overwritten by a newer image and the push went into
 * a registry no longer on screen.
 *
 * Fail-open on missing information: either token null (an older app, an unreadable port file, a reply
 * without the extended trailer) is unknown, never a mismatch. Only two present, different tokens refuse
 * (a token is per image; see the runtime's `HotSwanImageIdentity`). The refusal is a `Failed`, so the
 * full reload or the IDE's fall-back applies the edit.
 */
internal fun iosImageMismatchOrNull(expectedImageId: String?, repliedImageId: String?): String? {
  if (expectedImageId == null || repliedImageId == null || expectedImageId == repliedImageId) return null
  return "the reload reached the WRONG app image: this build pushed to the image the app's port file " +
    "names ($expectedImageId), but image $repliedImageId answered. A reload image is a complete second " +
    "Kotlin world with its own registries, so that reply describes a composition that is not on screen " +
    "and the edit would have been reported as applied without appearing. Doing the full reload instead"
}

/**
 * Parses the iOS device server's `hotswan_v2_port` file into a port, or null. Same tolerant line scan as
 * [parseDiscoveredPort], but this reads our own local file (no `adb` stderr to disambiguate), so it
 * accepts any valid TCP port rather than the 8601–8620 window: the server may scan past 8620, and a test
 * binds an ephemeral port.
 */
internal fun parseIosServerPort(raw: String): Int? =
  raw.lineSequence()
    .mapNotNull { it.trim().toIntOrNull() }
    .firstOrNull { it in 1..65535 }

/**
 * Prefix of the port file's second line, naming the Kotlin/Native image that bound the port
 * (`image=0x7f8e04@ExampleApp.debug.dylib`). Kept in lockstep with `hotswan-ios`'s
 * `HOTSWAN_PORT_FILE_IMAGE_PREFIX` (`HotSwanReloadServer.kt`), a separate build, so the literal is
 * duplicated and pinned by test. A whole line rather than a suffix of the port line, so
 * [parseIosServerPort] keeps working: `"8601 image=…".trim().toIntOrNull()` would be null.
 */
internal const val IOS_PORT_FILE_IMAGE_PREFIX: String = "image="

/**
 * The image token the port file's `image=` line records, or null when there is none (every app built
 * before the identity line), which means unknown, never "mismatch".
 */
internal fun parseIosServerImage(raw: String): String? = raw
  .lineSequence()
  .map { it.trim() }
  .firstOrNull { it.startsWith(IOS_PORT_FILE_IMAGE_PREFIX) }
  ?.removePrefix(IOS_PORT_FILE_IMAGE_PREFIX)
  ?.trim()
  ?.takeIf { it.isNotBlank() }

/**
 * The one read of `<documents>/`[HOTSWAN_PORT_FILE_NAME]'s image token. An absent or unreadable file and
 * an absent or blank `image=` line all give `null`, which callers must read as unknown.
 *
 * Shared by two independent questions that keep their own inferences:
 * [iosRuntimeReportsDeliveryAck] ("does this app's runtime ack deliveries?", an implication about the
 * container) and [iosContainerPortFileNamesImage] ("can a push through this container's port be
 * identity-checked?", the memo's admission test). Sharing the reader but not the inference keeps a
 * future change to the ack question from widening the memo's admission.
 */
internal fun iosPortFileImageOrNull(documents: File): String? =
  File(documents, HOTSWAN_PORT_FILE_NAME)
    .takeIf { it.isFile }
    ?.let { runCatching { it.readText() }.getOrNull() }
    ?.let { parseIosServerImage(it) }

/**
 * One op-stream manifest the push should consider: its file (to locate that module's
 * [ADAPTER_SUBJECTS_FILE_NAME] sibling) plus the already-read JSON body.
 */
internal data class ManifestSource(val file: File, val json: String)

/** The compiler's literal-key manifests beside each op-stream manifest (`LiteralKeyManifest.RELATIVE_DIR`). */
internal const val LITERAL_KEYS_DIR_NAME: String = "literal-keys"

/**
 * The literal-keys directory beside a manifest in [generatedDir]: [scope]'s, which the compile declares
 * as its output and a cache hit restores, when that compile wrote one; else the shared one.
 */
internal fun iosLiteralKeysDir(generatedDir: File, scope: String?): File {
  val shared = File(generatedDir, LITERAL_KEYS_DIR_NAME)
  return scope?.let { File(shared, it) }?.takeIf { it.isDirectory } ?: shared
}

/**
 * The literal keys a proven no-op has the app drop: every key of every source whose text is the
 * installed build's, as the installed snapshot's manifests record them, or null without a snapshot. A
 * file whose text differs keeps its patches; a file back at the installed text reads every literal at
 * its compiled default.
 */
internal fun iosNoOpLiteralKeys(installedSidecars: File?, read: (String) -> String?): List<String>? {
  val dir = installedSidecars?.let { File(it, LITERAL_KEYS_DIR_NAME) }?.takeIf { it.isDirectory } ?: return null
  val keys = LinkedHashSet<String>()
  val owner = iosManifestOwnerOf(dir)
  for (manifest in dir.listFiles { f -> f.isFile && f.name.endsWith(".keys") }.orEmpty().sortedBy { it.name }) {
    val parsed = runCatching { LiteralKeysText.parse(manifest.readText()) }.getOrNull() ?: continue
    // A manifest naming a file outside the module this snapshot belongs to came from another checkout's
    // compile through a shared build cache; its keys carry this app's file names, so dropping them would
    // drop patches of a file that is not back at the installed text.
    if (!iosIsFileOf(owner, parsed.source)) continue
    val text = read(parsed.source) ?: continue
    if (LiteralKeysText.sourceHash(text) == parsed.sourceHash) keys += parsed.keys
  }
  return keys.toList()
}

/** The module whose build wrote [dir]: its nearest ancestor with a build script, or null. Mirrors the IDE's reader. */
internal fun iosManifestOwnerOf(dir: File): File? {
  var d: File? = dir.absoluteFile
  var depth = 0
  while (d != null && depth++ < 40) {
    if (File(d, "build.gradle.kts").isFile || File(d, "build.gradle").isFile) return d
    d = d.parentFile
  }
  return null
}

/** Whether [source] lies in [module]; an unknown module keeps every file, as before the check existed. */
internal fun iosIsFileOf(module: File?, source: String): Boolean {
  module ?: return true
  val root = runCatching { module.canonicalPath }.getOrElse { module.absolutePath }
  val path = runCatching { File(source).canonicalPath }.getOrElse { File(source).absolutePath }
  return path.startsWith(root + File.separator)
}

/** `-Dhotswan.test.iosNoOpLiteralDrop=false` keeps a proven no-op from asking the app to drop literal patches. */
internal fun iosNoOpLiteralDropEnabled(): Boolean = System.getProperty("hotswan.test.iosNoOpLiteralDrop") != "false"

/**
 * Has the app drop the literal patches of files back at the installed text, and returns how many it
 * dropped: an uninstall of no blocks with the keys as its trailer. What could not be checked is said on
 * the diagnostic channel, since the no-op's own sentence then vouches for less.
 */
internal fun iosDropNoOpLiteralPatches(
  port: Int,
  expectedImageId: String?,
  installedSidecars: File?,
  uninstall: (Int, String?, IntArray, List<String>) -> IosUninstallOutcome,
  read: (String) -> String?,
  note: (String) -> Unit,
): Int {
  if (!iosNoOpLiteralDropEnabled() || !iosUninstallEnabled()) return 0
  val keys = iosNoOpLiteralKeys(installedSidecars, read)
  if (keys == null) {
    note(
      IOS_DIAGNOSTIC_NOTE_HEAD + "literal patches the app may hold were not checked at this no-op: no installed " +
        "snapshot records which file texts it was built from",
    )
    return 0
  }
  if (keys.isEmpty()) return 0
  return when (val outcome = uninstall(port, expectedImageId, IntArray(0), keys)) {
    is IosUninstallOutcome.Done -> outcome.literalsDropped ?: 0.also {
      note(IOS_DIAGNOSTIC_NOTE_HEAD + "the app cannot drop literal patches, so any it holds stay on screen at this no-op")
    }
    is IosUninstallOutcome.Refused -> 0.also {
      note(IOS_DIAGNOSTIC_NOTE_HEAD + "the app refused to drop literal patches at this no-op (${outcome.reason})")
    }
    is IosUninstallOutcome.NoAnswer -> 0.also {
      note(IOS_DIAGNOSTIC_NOTE_HEAD + "no answer to the literal patch drop at this no-op (${outcome.why})")
    }
  }
}

/** The installed build's kept sidecars under a dynamic-cache root: the one module snapshot there, or null. */
internal fun iosInstalledSidecarsUnder(cacheRoot: File?): File? =
  cacheRoot?.let { File(it, IosDynamicCacheDriver.INSTALLED_KLIB_DIR) }?.listFiles()
    ?.mapNotNull { File(it, IosDynamicCacheDriver.INSTALLED_SIDECARS_DIR).takeIf(File::isDirectory) }
    ?.singleOrNull()

/**
 * An op-stream manifest carries an element this host cannot faithfully map onto the wire: an op that is
 * not a number, an `ops`/`consts` field that is not an array, or a const of an unknown kind.
 *
 * A refusal, not a skip: ops and consts are positional (operands index the op array, `PUSH_CONST` names
 * a const by ordinal), so dropping one element shifts every later index while the stream stays
 * structurally valid and renders something the source never said. A warm-restart fall-back is always
 * better than applying the wrong program.
 */
internal class OpStreamManifestException(message: String) : IllegalArgumentException(message)

/**
 * Maps the produced op-stream manifest JSONs ([OpStreamManifestWriter] schema) into one
 * [Messages.OpStreamReloadRequest], or null when there is nothing to ship. Each composable becomes
 * `funKey → SerializedOpStream(ops, consts, valueParamCount)`; typed consts map I/B/S to
 * `IntConst`/`BoolConst`/`StringConst` and NESTED to `NestedConst`.
 *
 * Throws on malformed JSON, and [OpStreamManifestException] on an element it cannot faithfully map; the
 * caller turns both into a fall-back.
 *
 * [manifestJsons] is the own module's manifest followed by its dependency projects', so dependency
 * composables are carried too. The last manifest declaring a `funKey` wins, deterministically. The caller
 * has already refused cross-manifest duplicate declarations ([crossManifestDuplicateKeys]), so a clash
 * here is a true hash collision.
 */
internal fun buildOpStreamReloadRequest(
  manifestJsons: List<String>,
  buildId: String,
  pluginVersion: String,
  /**
   * The funKeys to carry, or null for every covered stream. The fast path passes the gate's
   * changed-reloadable set: an unchanged declaration runs its compiled baseline on the device. This
   * survives a relaunch because socket installs never advance the baseline shard: a declaration edited
   * three reloads ago stays in every changed set until a full copy promotes it, so a relaunched process
   * gets it re-pushed with the next edit.
   */
  includeFunKeys: Set<Int>? = null,
  /**
   * The image token this push expects to reach, from the port file's `image=` line
   * ([parseIosServerImage]), so the device can refuse a push that landed in a superseded image. Null
   * publishes no expectation.
   */
  expectedImageId: String? = null,
): Messages.OpStreamReloadRequest? {
  val streams = LinkedHashMap<Int, Messages.SerializedOpStream>()
  for (manifestJson in manifestJsons) {
    val root = MiniJson.parse(manifestJson) as? Map<*, *> ?: continue
    val composables = root["composables"] as? List<*> ?: continue
    for (entry in composables) {
      val obj = entry as? Map<*, *> ?: continue
      val funKey = (obj["funKey"] as? Number)?.toInt() ?: continue
      if (includeFunKeys != null && funKey !in includeFunKeys) continue
      streams[funKey] = manifestOpStream(obj)
    }
  }
  if (streams.isEmpty()) return null
  return Messages.OpStreamReloadRequest(buildId, pluginVersion, streams, expectedImageId)
}

/**
 * Maps one manifest op-stream object (`{ops,consts,valueParamCount}`, also the nested inner shape).
 * Refuses (throws [OpStreamManifestException]) rather than dropping an unreadable element, since both
 * arrays are positional. An absent `ops`/`consts` is fine: it describes the same empty sequence as an
 * empty array.
 */
private fun manifestOpStream(obj: Map<*, *>): Messages.SerializedOpStream {
  val ops = manifestArray(obj["ops"], "ops")
    .mapIndexed { index, element ->
      (element as? Number)?.toInt()
        ?: throw OpStreamManifestException("op #$index is not a number: ${describeJsonValue(element)}")
    }
    .toIntArray()
  val consts = manifestArray(obj["consts"], "consts").mapIndexed(::manifestConst)
  val valueParamCount = (obj["valueParamCount"] as? Number)?.toInt() ?: 0
  return Messages.SerializedOpStream(ops, consts, valueParamCount)
}

/**
 * `raw` as a JSON array, or empty when absent. A present non-array is a refusal: reading it as empty
 * would erase a whole op-stream.
 */
private fun manifestArray(raw: Any?, field: String): List<*> = when (raw) {
  null -> emptyList<Any?>()
  is List<*> -> raw
  else -> throw OpStreamManifestException("`$field` is not an array: ${describeJsonValue(raw)}")
}

/** A short, non-throwing rendering of an unexpected JSON value for a refusal message. */
private fun describeJsonValue(value: Any?): String =
  value?.toString()?.take(60) ?: "null"

/**
 * Maps one manifest const object (`{"type":"I"|"B"|"S"|"VC"|"FL"|"LN"|"DB"|"NESTED", …}`) to
 * [Messages.SerializedConst]. An unknown `type` (a newer producer's manifest read by an older host) is
 * refused, never dropped: const references are ordinals, so a dropped const shifts every later one.
 */
private fun manifestConst(index: Int, raw: Any?): Messages.SerializedConst {
  val obj = raw as? Map<*, *>
    ?: throw OpStreamManifestException("const #$index is not an object: ${describeJsonValue(raw)}")
  return when (obj["type"]) {
    "I" -> Messages.SerializedConst.IntConst((obj["value"] as? Number)?.toInt() ?: 0)
    "B" -> Messages.SerializedConst.BoolConst(obj["value"] as? Boolean ?: false)
    "S" -> Messages.SerializedConst.StringConst(obj["value"] as? String ?: "")
    // `bits` is read via `Number.toLong()`: MiniJson decodes an integer token to a full-range `Long`, so a
    // 32-bit ARGB (e.g. 0xFF1B1F3B = 4279967547, beyond Int range) is preserved with no narrowing.
    "VC" -> Messages.SerializedConst.ValueClassConst(
      kind = (obj["kind"] as? Number)?.toInt() ?: 0,
      bits = (obj["bits"] as? Number)?.toLong() ?: 0L,
    )
    // Raw Float/Long/Double primitives: FL/DB carry `Float`/`Double.toRawBits()` (the same integer-token
    // `bits` channel as VC), LN carries the `Long` value. Without them, a covered op-stream that
    // const-folds a bare `1f`/`0L`/`0.0` (e.g. `Modifier.weight(1f)`) could not be pushed.
    "FL" -> Messages.SerializedConst.FloatConst(Float.fromBits(((obj["bits"] as? Number)?.toInt() ?: 0)))
    "LN" -> Messages.SerializedConst.LongConst((obj["value"] as? Number)?.toLong() ?: 0L)
    "DB" -> Messages.SerializedConst.DoubleConst(Double.fromBits(((obj["bits"] as? Number)?.toLong() ?: 0L)))
    "NESTED" -> Messages.SerializedConst.NestedConst(
      manifestOpStream(
        obj["stream"] as? Map<*, *>
          ?: throw OpStreamManifestException("const #$index is NESTED but carries no `stream` object"),
      ),
    )
    else -> throw OpStreamManifestException(
      "const #$index has an unknown type ${describeJsonValue(obj["type"])} — this plugin build cannot " +
        "faithfully encode it (a manifest produced by a NEWER HotSwan?)",
    )
  }
}

/**
 * The wire-skew note to print for a device reply, or `""` for silence.
 *
 * Only a stated contradiction from `Protocol.wireProtocolDiagnosis` is reported, never its "cannot tell"
 * arm: the version rides an optional trailer, so a current runtime sending a bare `Ok` announces nothing,
 * and a healthy reload must not print a version-skew paragraph on every save.
 */
internal fun iosWireSkewNote(peerVersion: Int?, peerLabel: String = "the iOS runtime"): String {
  if (peerVersion == null || peerVersion == Protocol.WIRE_PROTOCOL_VERSION) return ""
  return Protocol.wireProtocolDiagnosis(peerVersion, peerLabel).orEmpty()
}

/**
 * Opens `127.0.0.1:[port]`, writes the encoded `0x1B` request frame, and reads and decodes the `0x1C`
 * reply. `RestartRequired`/`Failed` give [OpStreamPushResult.Failed]; socket failures propagate for
 * [pushOpStreamReloadOverSocket] to map to a fall-back.
 *
 * An `Ok` is checked in two stages:
 *  1. who answered ([iosImageMismatchOrNull]): a reply from an image the port file does not name
 *     describes a registry nobody renders, so its counts are not consulted;
 *  2. what landed ([verifyPushLanded]) against [requiredFunKeys] and the reply's rejected keys, so a
 *     partial install becomes [OpStreamPushResult.Applied] only when nothing the edit depended on was
 *     refused. Rejection reasons are passed through, and incidental rejections ride along on
 *     [OpStreamPushResult.Applied.incidentallyRejected].
 */
private fun sendOpStreamReload(
  request: Messages.OpStreamReloadRequest,
  port: Int,
  connectTimeoutMs: Int,
  readTimeoutMs: Int,
  requiredFunKeys: Set<Int>,
  nameOf: (Int) -> String?,
): OpStreamPushResult {
  val frame = Protocol.encodeOpStreamReloadRequest(request)
  Socket().use { socket ->
    socket.tcpNoDelay = true
    socket.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
    socket.soTimeout = readTimeoutMs
    socket.getOutputStream().apply {
      write(frame)
      flush()
    }
    return when (val response = readOpStreamResponseFrame(socket.getInputStream())) {
      is Messages.OpStreamReloadResponse.Ok -> {
        // Who answered, checked before the install verdict is believed; see [iosImageMismatchOrNull].
        val mismatch = iosImageMismatchOrNull(request.expectedImageId, response.imageId)
        if (mismatch != null) return OpStreamPushResult.Failed(mismatch)
        val pushedCount = request.streams.size
        val blocking = verifyPushLanded(
          installedCount = response.installedCount,
          pushedCount = pushedCount,
          rejectedFunKeys = response.rejectedFunKeys,
          requiredFunKeys = requiredFunKeys,
          nameOf = nameOf,
          // Carry the device's own reason into the refusal message.
          reasonOf = response.rejectionReasons::get,
        )
        if (blocking != null) {
          OpStreamPushResult.Failed(blocking)
        } else {
          val incidental = response.rejectedFunKeys?.distinct().orEmpty()
          OpStreamPushResult.Applied(
            installedCount = response.installedCount,
            port = port,
            pushedCount = pushedCount,
            // The version skew the device announced on the extended trailer.
            wireSkewNote = iosWireSkewNote(response.wireProtocolVersion),
            incidentallyRejected = incidental.map { nameOf(it) ?: "funKey=$it" }.sorted(),
            // The same renderer the blocking branch uses, so an incidental decline also says why.
            // `removePrefix(".")`: the renderer opens with `". The app's reason(s): …"` for a sentence
            // without a final period, while this one ends "…falls back to the full reload.", which would
            // render `full reload.. The app's reason(s)`. The empty case stays "".
            incidentallyRejectedReasons =
            deviceRejectionReasons(incidental, nameOf, response.rejectionReasons::get).removePrefix("."),
          )
        }
      }
      is Messages.OpStreamReloadResponse.RestartRequired ->
        OpStreamPushResult.Failed("restart required: ${response.reason}")
      is Messages.OpStreamReloadResponse.Failed -> OpStreamPushResult.Failed(response.message)
    }
  }
}

//
// Polling the device's reload-health ledger after a push.
//
// The device keeps a ledger (`IosReloadHealthRecorder`, the `0x1D`/`0x1E` frame pair) of what happened
// after the reply went out: reloads the state-safety gate accepted and then reverted, and
// reload-attributed crashes the backstop contained. Both are invisible to the reply. A revert becomes an
// [OpStreamPushResult.Failed] whose reason carries [IOS_DEVICE_REVERT_MARKER], routing through the same
// `FastDecision.COPY` arm as a latched revert, so the full reload applies the edit. A containment is a
// `quiet` note and does not downgrade the push: the reload is installed, its body threw, and relinking
// would not change that.
//

/**
 * One `0x1E` reload-health reply. Every field except [containedCount]/[reloadGeneration] is omitted by
 * the device until the thing it describes has happened, so an absent `revertedCount` is exactly `0`,
 * never "unknown".
 */
internal data class IosReloadHealth(
  val containedCount: Long = 0,
  val lastContainedAtUnixMs: Long? = null,
  val lastContainedKey: String? = null,
  val reloadGeneration: Long = 0,
  val containsThisEpoch: Long = 0,
  val containBudget: Long = 0,
  val revertedCount: Long = 0,
  val lastRevertedAtUnixMs: Long? = null,
  val lastRevertedKey: String? = null,
  /**
   * Reloads the shape gate kept but had to reset the group for: the edit is on screen, at the price of
   * that composable's own `remember`s and every `remember` in what it composes. Neither a revert (old
   * code on screen) nor a containment (the body threw). Absent on older runtimes, which reads as `0`.
   */
  val stateResetCount: Long = 0,
  val lastStateResetAtUnixMs: Long? = null,
  val lastStateResetKey: String? = null,
  /**
   * Distinct kinds of state this app cannot save: a value the codec cannot encode restores as its
   * `init()` default after the next warm restart. A level, not an event: the device mirrors its codec's
   * current tally, so this does not accumulate across reloads.
   */
  val unsaveableStateKinds: Long = 0,
  val imageId: String? = null,
  /**
   * `0` when none of the app's recomposers is running: the composition has stopped, and no reload
   * reaches the screen until it restarts. Sent only in that state, so null means running or a runtime
   * that does not say.
   */
  val runningRecomposers: Long? = null,
)

/**
 * Parses the device's health JSON, or null when it is not an object or has no `containedCount` (the one
 * field every health payload has; its absence means this is not a health reply). Tolerant: unknown
 * fields are ignored and optional fields default to zero.
 */
internal fun parseIosReloadHealth(json: String): IosReloadHealth? {
  val obj = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return null
  val long = { key: String -> (obj[key] as? Number)?.toLong() }
  val text = { key: String -> (obj[key] as? String)?.takeIf { it.isNotBlank() } }
  return IosReloadHealth(
    containedCount = long("containedCount") ?: return null,
    lastContainedAtUnixMs = long("lastContainedAt"),
    lastContainedKey = text("lastContainedKey"),
    reloadGeneration = long("reloadGeneration") ?: 0,
    // Omitted whenever the current epoch has contained nothing, so a clean payload stays identical and
    // an older runtime reports 0.
    containsThisEpoch = long("containsThisEpoch") ?: 0,
    containBudget = long("containBudget") ?: 0,
    revertedCount = long("revertedCount") ?: 0,
    lastRevertedAtUnixMs = long("lastRevertedAt"),
    lastRevertedKey = text("lastRevertedKey"),
    stateResetCount = long("stateResetCount") ?: 0,
    lastStateResetAtUnixMs = long("lastStateResetAt"),
    lastStateResetKey = text("lastStateResetKey"),
    unsaveableStateKinds = long("unsaveableStateKinds") ?: 0,
    imageId = text("imageId"),
    runningRecomposers = long("runningRecomposers"),
  )
}

/**
 * Sends a no-payload `0x1D` request to `127.0.0.1:[port]` and decodes the `0x1E` reply, or null. Uses a
 * fresh socket (the push's own was consumed by the `0x1B`/`0x1C` exchange) and never throws: this is a
 * diagnostic on top of a reload that already succeeded, so an unreachable, older or foreign server
 * yields null ([IosHealthVerdict.Silent]).
 *
 * [settleMs] is slept before the request because these verdicts come from the reload's own
 * recomposition (the state-safety gate runs when the reloaded composable next settles). Short timeouts:
 * a device that cannot answer promptly tells us nothing, and silence must never delay a reload.
 */
internal fun pollIosReloadHealth(
  port: Int,
  settleMs: Long = IOS_HEALTH_SETTLE_MS,
  connectTimeoutMs: Int = 400,
  readTimeoutMs: Int = 700,
): IosReloadHealth? = try {
  if (settleMs > 0) Thread.sleep(settleMs)
  Socket().use { socket ->
    socket.tcpNoDelay = true
    socket.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
    socket.soTimeout = readTimeoutMs
    socket.getOutputStream().apply {
      write(byteArrayOf(Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST, 0, 0, 0, 0))
      flush()
    }
    val input = DataInputStream(socket.getInputStream())
    if (input.readByte() != Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE) {
      null // an older runtime or a foreign server: "unavailable", never an error.
    } else {
      val size = input.readInt()
      if (size !in 0..IOS_HEALTH_MAX_RESPONSE_BYTES) {
        null
      } else {
        parseIosReloadHealth(String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8))
      }
    }
  }
} catch (@Suppress("SwallowedException") e: Exception) {
  null
}

/**
 * How long [pollIosReloadHealth] lets the reload's own recomposition settle before reading the ledger:
 * the cap, not a fixed wait.
 *
 * What is waited for is `HotSwanBlocks.finishReloadGate`, which the device runs as a Compose side
 * effect on the recomposition `install` triggered, after the `0x1C` `Ok` arrived. The ledger cannot say
 * that the gate has run and passed: `reloadGeneration` advances inside `install` itself (before the
 * reply), and `revertedCount` / `containedCount` move only when something went wrong. The render
 * confirm's `opstream` channel does report how many armed gates were consumed, so it is asked first,
 * with this as its cap, and the ledger is read as soon as every gate the push armed is consumed
 * ([iosGatesJudged]). That is safe because the device writes a gate's revert to the ledger before
 * counting the gate consumed. The full wait remains for an answer that cannot say so; without it, a
 * revert would only surface on the next push.
 */
internal const val IOS_HEALTH_SETTLE_MS: Long = 200

/**
 * Whether the render confirm says the ledger read has nothing left to wait for: the answer is about an
 * op-stream push and every gate that push armed was consumed. A push that armed none is not judged: a
 * key composed without a gate re-runs on the next frame with nothing to mark it, and the sleep still
 * covers a throw there.
 */
internal fun iosGatesJudged(confirm: IosRenderConfirm?): Boolean =
  confirm != null &&
    confirm.settled &&
    confirm.generation >= IOS_OPSTREAM_RENDER_GENERATION_BASE &&
    confirm.gateArmedKeys > 0 &&
    confirm.gateConsumedKeys >= confirm.gateArmedKeys

/**
 * The reason a push fails with when only the render confirm saw its revert (the ledger said nothing),
 * worded like the ledger's, whose route it takes.
 */
internal fun iosReportedRevertReason(confirm: IosRenderConfirm?): String =
  "the app installed this reload and then REVERTED it: its state-safety gate took back " +
    "${confirm?.gateRevertedKeys ?: 0} of the ${confirm?.gateArmedKeys ?: 0} update(s) it judged, because the " +
    "interpreted body did not reproduce the compiled one faithfully. Your edit is NOT on screen; this build does the " +
    "full reload instead, which applies it."

/** `-Dhotswan.test.iosSettleByConfirm=false` restores the fixed [IOS_HEALTH_SETTLE_MS] sleep before the ledger read. */
internal fun iosSettleByConfirm(): Boolean = System.getProperty("hotswan.test.iosSettleByConfirm") != "false"

/**
 * The delta route's wait before its ledger read. [IOS_HEALTH_SETTLE_MS] exists because the socket arm's
 * `Ok` arrives before the composition judged the push; a delta's ack does not, since the device
 * withholds `delta-installed` until its own settle pass (at least 250 ms after the install and every
 * armed gate consumed; a revert takes the whole delta back as `delta-reverted`). What a sleep would
 * still catch is a coroutine the backstop contains shortly after that pass, which the next read reports
 * ([takeIosLateContainmentNote]). `-Dhotswan.test.iosDeltaHealthSettleMs=200` restores the sleep.
 */
internal fun iosDeltaHealthSettleMs(): Long =
  System.getProperty("hotswan.test.iosDeltaHealthSettleMs")
    ?.toLongOrNull()
    ?.takeIf { it in 0L..IOS_DELTA_HEALTH_SETTLE_CAP_MS }
    ?: 0L

/** The largest [iosDeltaHealthSettleMs] the switch accepts; beyond it the host would spend the device's ack budget. */
internal const val IOS_DELTA_HEALTH_SETTLE_CAP_MS: Long = 2_000L

/** [pollIosReloadHealth] as the delta route asks it: after [iosDeltaHealthSettleMs], not [IOS_HEALTH_SETTLE_MS]. */
internal fun pollIosDeltaReloadHealth(port: Int): IosReloadHealth? =
  pollIosReloadHealth(port, settleMs = iosDeltaHealthSettleMs())

/** Sanity bound on a `0x1E` payload (the real one is about 100 bytes); mirrors the IDE client's ceiling. */
internal const val IOS_HEALTH_MAX_RESPONSE_BYTES: Int = 16 * 1024

//
// The render confirm for the op-stream (socket, instant) path.
//
// `OpStreamReloadHandler` replies `Ok(installedCount)` before the composition's verdict exists, so a
// socket success means installed, not rendered. `HotSwanBlocks` arms a post-settle gate per install and
// consumes it on the recomposition that runs the new body; the device brackets each push in a ledger
// and answers the `0x1F` render confirm's `opstream` channel from it, and this is the half that asks.
//
// A consumed gate proves the composable re-ran with the installed body: more than `installedCount` (a
// map insertion) and less than a pixel (nothing here looks at what was drawn). No sentence here may
// promise a pixel.
//

/**
 * One `0x20` render-confirm reply on the `opstream` channel: the device's account of what its
 * composition did with the push this host just made.
 *
 * Every count is a device count, kept apart from the receipt's `acceptedClasses` (a device count on
 * this arm and a host count on the delta arm; see [ReceiptLeg.acceptedClasses]); the rendered fact
 * travels in [ReceiptLeg.renderedClasses].
 *
 * @property generation which push these numbers describe. Op-stream generations start at
 *   [IOS_OPSTREAM_RENDER_GENERATION_BASE]; anything below came from a runtime that predates the channel
 *   and answered from its literal ledger (see [iosRenderVerdict]).
 * @property settled a record for this channel exists and was read: we measured. Never "your edit is
 *   live"; only the counts together say that.
 * @property installedKeys streams the device accepted on that push (its twin of `Ok.installedCount`).
 * @property gateArmedKeys of those, how many armed a post-settle gate: the subset about which anything
 *   is observable. `installedKeys - gateArmedKeys` is its own outcome.
 * @property gateConsumedKeys of the armed, how many gates the composition has consumed (composables
 *   that re-ran with the new body).
 * @property gateRevertedKeys of the consumed, how many the state-safety gate then discarded.
 * @property ungatedComposedKeys of the unarmed, how many the app has composed anyway: the body runs in a
 *   live composition with nothing judging it (the device's gate accepts such a key on its
 *   `no-pending-mark` exit). Neither success nor failure, and not "rendered". `0` on older runtimes.
 */
internal data class IosRenderConfirm(
  val generation: Long,
  val settled: Boolean,
  val installedKeys: Int = 0,
  val gateArmedKeys: Int = 0,
  val gateConsumedKeys: Int = 0,
  val gateRevertedKeys: Int = 0,
  val ungatedComposedKeys: Int = 0,
  /**
   * Of the consumed gates, how many kept their body without comparing its slots: the composable's live
   * instances moved between the two captures (a list scrolled or grew). The body re-ran; only its state
   * went unchecked. `0` on older runtimes.
   */
  val gateUnadjudicatedKeys: Int = 0,
)

/**
 * Parses the device's `0x20` `opstream` body, or null when it is not an object or has no `generation`
 * (the one field every confirm body has). Tolerant: unknown fields are ignored and optional counts
 * default to `0`.
 */
internal fun parseIosRenderConfirm(json: String): IosRenderConfirm? {
  val obj = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return null
  val int = { key: String -> (obj[key] as? Number)?.toInt() ?: 0 }
  return IosRenderConfirm(
    generation = (obj["generation"] as? Number)?.toLong() ?: return null,
    settled = obj["settled"] as? Boolean ?: false,
    installedKeys = int("installedKeys"),
    gateArmedKeys = int("gateArmedKeys"),
    gateConsumedKeys = int("gateConsumedKeys"),
    gateRevertedKeys = int("gateRevertedKeys"),
    ungatedComposedKeys = int("ungatedComposedKeys"),
    gateUnadjudicatedKeys = int("gateUnadjudicatedKeys"),
  )
}

/**
 * The note for gates that kept a body without comparing its slots, or null; otherwise such a keep would
 * print like a verified one. A note, not a caveat: the body re-ran and the edit is on screen; what went
 * unchecked is the state under it.
 */
internal fun iosUnadjudicatedNote(confirm: IosRenderConfirm?): String? {
  if (confirm == null || !confirm.settled || confirm.generation < IOS_OPSTREAM_RENDER_GENERATION_BASE) return null
  val unjudged = confirm.gateUnadjudicatedKeys.takeIf { it > 0 } ?: return null
  return "$unjudged of the update(s) that re-ran were kept without the state-safety check: the composable's live " +
    "instances moved while the reload ran (a list scrolled or grew), so its slots could not be compared. The edit is " +
    "on screen; if state inside it looks wrong, rebuild and relaunch."
}

/**
 * Asks the app what its composition did with the op-stream push: a `0x1F` on the `opstream` channel,
 * answered `0x20`. Null on every failure, which leaves the outcome unchanged. Its own connection, never
 * throws, caps its own wait (the rules [confirmRender] follows on Android and [pollIosReloadHealth]
 * here), since the push was already applied.
 *
 * It asks for [IOS_RENDER_CONFIRM_NEWEST_GENERATION] because the `Ok` trailer carries no generation, then
 * reads back which generation the device answered about. The device's accept loop is serial and this
 * ask follows the host's own push, so "the newest" is that push; [iosRenderVerdict] refuses anything
 * outside the op-stream generation space.
 */
internal fun confirmIosOpStreamRender(
  port: Int,
  waitMs: Long = IOS_RENDER_CONFIRM_WAIT_MS,
  connectTimeoutMs: Int = 400,
): IosRenderConfirm? = try {
  Socket().use { socket ->
    socket.tcpNoDelay = true
    socket.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
    // The device blocks up to `waitMs`; the read must outlive that or a healthy slow settle would read as
    // unproven. The margin covers the connect and the device's own 20 ms poll granularity.
    socket.soTimeout = (waitMs + 2_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val body = """{"generation":$IOS_RENDER_CONFIRM_NEWEST_GENERATION,"waitMs":$waitMs,"channel":"opstream"}"""
      .toByteArray(Charsets.UTF_8)
    socket.getOutputStream().apply {
      write(buildFrameBytes(FRAME_TYPE_RELOAD_CONFIRM_REQUEST, body))
      flush()
    }
    val input = DataInputStream(socket.getInputStream())
    if (input.readByte() != FRAME_TYPE_RELOAD_CONFIRM_RESPONSE) {
      null // a runtime older than the frame answers `0x1C Failed`: "unavailable", never an error.
    } else {
      val size = input.readInt()
      if (size !in 0..IOS_HEALTH_MAX_RESPONSE_BYTES) {
        null
      } else {
        parseIosRenderConfirm(String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8))
      }
    }
  }
} catch (@Suppress("SwallowedException") e: Exception) {
  null
}

/**
 * How long the device may wait for its composition to consume the gates this push armed. The gate runs
 * on the recomposition the install triggers (one frame on a live screen), and the happy path never asks
 * with it (the settle ask, capped at [IOS_HEALTH_SETTLE_MS], already returned the settled record). The
 * whole budget goes only to the answer that must be right and slow: "the composition did not re-run any
 * of it". Within the device's own `MAX_CONFIRM_WAIT_MS` and socket read timeout.
 */
internal const val IOS_RENDER_CONFIRM_WAIT_MS: Long = 1_500

/**
 * `-1`: "answer about your newest op-stream push". The same sentinel the literal channel uses for "no
 * record", which is what the device answers when it has none.
 */
internal const val IOS_RENDER_CONFIRM_NEWEST_GENERATION: Long = -1

/**
 * The first op-stream render generation, which identifies an older runtime. A runtime without the
 * `channel` field answers every `0x1F` from its literal ledger, whose generations are `1, 2, 3, …`.
 * Mirrors `OpStreamRenderRecorder.GENERATION_BASE` in `hotswan-ios` (a separate build,
 * hand-duplicated); the spaces are disjoint, so a generation below this proves the answer came from the
 * wrong ledger, and [iosRenderVerdict] refuses it.
 */
internal const val IOS_OPSTREAM_RENDER_GENERATION_BASE: Long = 1_000_000_000

/**
 * What one render confirm established. Six states, because the two that are neither success nor
 * failure must not be folded into either.
 */
internal sealed interface IosRenderVerdict {

  /**
   * Nobody answered, or the answer was not about this channel (an older runtime, an unreachable app, an
   * unparseable body, a device with no record); [why] names which. The outcome is unchanged, but it is
   * said: "the instrument was dark" and "the instrument read clean" must not print identically.
   */
  data class Unanswered(val why: String) : IosRenderVerdict

  /**
   * The device installed [installedKeys] update(s) and none of those composables has been on screen in
   * this process: no gate armed and no composition handle, so nothing could consume one. Neither success
   * (nothing re-ran) nor failure (nothing went wrong).
   */
  data class NotObservable(val installedKeys: Int) : IosRenderVerdict

  /**
   * [ungatedKeys] of the [installedKeys] installed are composables the app has composed, so a live
   * composition runs the new body, yet no gate armed for them: the device holds no compiled baseline to
   * judge them against (it captures one only while nothing is installed for that key, so a key whose
   * first install landed off screen stays ungated for the life of the process). The device's gate accepts
   * such a key on its `no-pending-mark` exit, having compared nothing. Neither [Rendered] (a false green)
   * nor [NotObservable] (the composable is on screen): reported as unverified.
   */
  data class UngatedInstall(val ungatedKeys: Int, val installedKeys: Int) : IosRenderVerdict

  /**
   * Every installed update re-ran: [consumedKeys] gates armed and consumed, none reverted, and no
   * installed key left unobservable, so no per-key correlation is needed.
   */
  data class Rendered(val consumedKeys: Int) : IosRenderVerdict

  /**
   * Something re-ran and something did not: some armed gates were still pending when the budget expired,
   * or some installed keys never armed one. Reported with all three numbers and not rounded either way:
   * the confirm counts keys, and the push carries incidental streams besides the edit, so whether the
   * edited key rendered cannot be told.
   */
  data class PartlyObserved(
    val consumedKeys: Int,
    val armedKeys: Int,
    val installedKeys: Int,
  ) : IosRenderVerdict

  /**
   * [armedKeys] gates armed and the composition consumed none within the budget: positive evidence that
   * no installed body ran (the composable is off screen, or the main thread is not running).
   */
  data class NotRendered(val armedKeys: Int) : IosRenderVerdict

  /**
   * [revertedKeys] of the bodies that re-ran were then discarded by the device's post-settle
   * state-safety gate, so those composables show the compiled code again. Distinct from [NotRendered]:
   * the remedy differs, and the device also latches a reason that sends the next push to the full reload.
   */
  data class Reverted(val revertedKeys: Int, val armedKeys: Int) : IosRenderVerdict
}

/**
 * Classifies one confirm reply. Total: every state is reachable and named. Evidence first: a revert
 * outranks everything, then "nothing was observable", then "nothing re-ran", then the positive shapes.
 */
internal fun iosRenderVerdict(confirm: IosRenderConfirm?): IosRenderVerdict = when {
  confirm == null ->
    IosRenderVerdict.Unanswered("the app did not answer the render confirm")
  // The device has no record of a push on this channel: a warm restart put a new image behind this
  // port, or the ask arrived before the push was bracketed.
  !confirm.settled ->
    IosRenderVerdict.Unanswered("the app reported no render record for this push")
  // An older runtime ignores `channel` and answers from its literal ledger, whose generations are
  // disjoint from the op-stream space; reading those numbers as this push's would be wrong.
  confirm.generation < IOS_OPSTREAM_RENDER_GENERATION_BASE ->
    IosRenderVerdict.Unanswered(
      "this app's HotSwan iOS runtime predates the render confirm for instant reloads",
    )
  confirm.gateRevertedKeys > 0 ->
    IosRenderVerdict.Reverted(confirm.gateRevertedKeys, confirm.gateArmedKeys)
  confirm.gateArmedKeys > 0 && confirm.gateConsumedKeys == 0 ->
    IosRenderVerdict.NotRendered(confirm.gateArmedKeys)
  // Composed but ungated, with nothing else gated: the bodies run unverified. Checked before
  // [NotObservable] so an unchecked acceptance is never reported as "off screen".
  confirm.gateArmedKeys == 0 && confirm.ungatedComposedKeys > 0 ->
    IosRenderVerdict.UngatedInstall(confirm.ungatedComposedKeys, confirm.installedKeys)
  confirm.gateArmedKeys == 0 ->
    IosRenderVerdict.NotObservable(confirm.installedKeys)
  confirm.gateConsumedKeys >= confirm.gateArmedKeys && confirm.gateArmedKeys >= confirm.installedKeys ->
    IosRenderVerdict.Rendered(confirm.gateConsumedKeys)
  else -> IosRenderVerdict.PartlyObserved(
    consumedKeys = confirm.gateConsumedKeys,
    armedKeys = confirm.gateArmedKeys,
    installedKeys = confirm.installedKeys,
  )
}

/**
 * The receipt's tri-state from a render verdict. `null` means "the app did not say", never "the app said
 * no" (see [ReloadReceiptLegDraft.reachedScreen]). `true` only when every installed update armed a gate
 * and every gate was consumed with nothing reverted; any shortfall is `null`, since this host counts keys
 * and cannot tell whether the edited one is in the observed half. `false` only on positive contrary
 * evidence: nothing re-ran, or what re-ran was reverted.
 */
internal fun iosRenderReachedScreen(verdict: IosRenderVerdict): Boolean? = when (verdict) {
  is IosRenderVerdict.Rendered -> true
  is IosRenderVerdict.NotRendered, is IosRenderVerdict.Reverted -> false
  is IosRenderVerdict.Unanswered,
  is IosRenderVerdict.NotObservable,
  is IosRenderVerdict.UngatedInstall,
  is IosRenderVerdict.PartlyObserved,
  -> null
}

/**
 * How many installed updates the composition provably re-ran, or `null` when nothing was measured. Its
 * own receipt field ([ReceiptLeg.renderedClasses]), because `acceptedClasses` is a device count on this
 * arm and a host count on the delta arm, and this answers a different question from either.
 */
internal fun iosRenderedKeyCount(verdict: IosRenderVerdict): Int? = when (verdict) {
  is IosRenderVerdict.Rendered -> verdict.consumedKeys
  is IosRenderVerdict.PartlyObserved -> verdict.consumedKeys
  is IosRenderVerdict.NotRendered -> 0
  is IosRenderVerdict.Reverted -> 0
  is IosRenderVerdict.NotObservable -> 0
  // Not `ungatedKeys`: those bodies run, but nothing verified them, and this counts provable re-runs.
  is IosRenderVerdict.UngatedInstall -> 0
  is IosRenderVerdict.Unanswered -> null
}

/**
 * What the developer is told beside the reload line: one sentence per true thing, and never a claim
 * about a pixel (the strongest word available is "re-ran", which a consumed gate measures). A note on
 * every outcome, including the good one, so a confirmed and an unconfirmed reload never print
 * identically.
 */
internal fun iosRenderNote(verdict: IosRenderVerdict): String = when (verdict) {
  is IosRenderVerdict.Rendered ->
    "the app's composition re-ran the new body for all ${verdict.consumedKeys} installed update(s) — " +
      "the device's own proof the code executed (it is not a proof about pixels)"
  is IosRenderVerdict.PartlyObserved ->
    "the app's composition re-ran the new body for ${verdict.consumedKeys} of the " +
      "${verdict.installedKeys} installed update(s) (${verdict.armedKeys} of them were on screen to be " +
      "observed at all) within ${IOS_RENDER_CONFIRM_WAIT_MS}ms; if the composable you edited is not " +
      "among them, re-navigate to it or save again"
  is IosRenderVerdict.NotRendered ->
    "the app installed ${verdict.armedKeys} update(s) and its composition did NOT re-run any of them " +
      "within ${IOS_RENDER_CONFIRM_WAIT_MS}ms, so your edit is not on screen — that composable is not " +
      "being displayed (navigate to it), or the app's main thread is not running"
  // No promise about the next save: the device's latch is consumed only by the next socket push, so a
  // next save that rides a delta does not take the full reload.
  is IosRenderVerdict.Reverted ->
    "the app re-ran ${verdict.revertedKeys} of the installed update(s) and its post-settle gate took " +
      "them back, so your edit is not on screen; the app's log says why (HOTSWAN reload REVERTED)"
  is IosRenderVerdict.NotObservable ->
    "the app installed ${verdict.installedKeys} update(s), and none of those composables has been on " +
      "screen in this app run — so this reload confirms nothing either way about what you are looking at"
  is IosRenderVerdict.UngatedInstall ->
    "the app installed ${verdict.installedKeys} update(s) and ran ${verdict.ungatedKeys} of them without " +
      "a safety gate — those composables were first reloaded while off screen, so the app kept no " +
      "original to check them against and nothing verified what they did. Restart the app to get that " +
      "check back for them"
  is IosRenderVerdict.Unanswered ->
    "the update(s) were installed, but ${verdict.why}, so nothing on the device has confirmed the " +
      "composition re-ran them"
}

/**
 * Whether a render verdict changes the reload's outcome: printed under `hotswan-ios: render check`
 * (the IDE shows it as an amber `partial:`) instead of the neutral `note`. Amber when a green would
 * claim more than the device said: nothing re-ran, what re-ran was taken back, the bodies run with no
 * gate, or nothing answered. [IosRenderVerdict.PartlyObserved] and [IosRenderVerdict.NotObservable] stay
 * notes: they are the ordinary off-screen shapes, and the confirm counts keys, so it cannot say whether
 * the edited one is among them.
 */
internal fun iosRenderNeedsCaveat(verdict: IosRenderVerdict): Boolean = when (verdict) {
  is IosRenderVerdict.NotRendered,
  is IosRenderVerdict.Reverted,
  is IosRenderVerdict.UngatedInstall,
  is IosRenderVerdict.Unanswered,
  -> true
  is IosRenderVerdict.Rendered,
  is IosRenderVerdict.PartlyObserved,
  is IosRenderVerdict.NotObservable,
  -> false
}

/**
 * What a zero-update says instead of a render note: nothing was pushed, so there is nothing to confirm;
 * what matters is whether the zero is proven to be nothing to do ([OpStreamPushResult.Applied.noOpProven]),
 * which is also what the IDE shows.
 */
internal fun iosZeroUpdateNote(proven: Boolean, literalPatchesDropped: Int = 0): String = if (proven && literalPatchesDropped > 0) {
  "nothing to push: no declaration this iOS build compiles changed, and the app runs the build its baseline " +
    "describes; it still held $literalPatchesDropped literal patch(es) for files back on that build's text, which it " +
    "dropped, so their compiled values render on its next frame"
} else if (proven) {
  "nothing to push: no declaration this iOS build compiles changed, and the app runs the build its baseline " +
    "describes, so the screen already shows this source"
} else {
  "nothing was pushed, and this zero is not proven to be nothing to do: the baseline it was measured against " +
    "cannot vouch for what the app runs (it relaunched since the last full reload, or the baseline predates " +
    "that check), so it is reported as not applied"
}

/** What a post-push ledger read adds to the push's outcome. */
internal sealed interface IosHealthVerdict {

  /**
   * The device could not be asked or did not answer (no port file, an unparseable one, a runtime older
   * than `0x1D`, a timeout, a throw); [why] names which. Like [Clean] it leaves the outcome untouched
   * (only a positive ledger report may change it, or every older runtime and timing hiccup would fail a
   * reload that applied), but it must not be collapsed into [Clean]: "the device did not answer" and "the
   * device answered clean" are different facts, and the developer must be told when the evidence channel
   * is dark.
   */
  data class Silent(val why: String) : IosHealthVerdict

  /**
   * The device answered, and its ledger reports nothing attributable to this push: the only quiet result
   * that is evidence of anything. See [Silent].
   */
  object Clean : IosHealthVerdict

  /**
   * The device answered and reported events it could not place in time: `revertedCount` or
   * `containedCount` without the matching `lastRevertedAt` / `lastContainedAt` (both optional, so any
   * runtime older than the stamped ledger can send this). An event stamped before this push is provably
   * another push's and stays [Clean]; an unstamped one cannot be placed, and grading it [Clean] would let
   * a real revert read as all-clear. Like [Silent], it does not change the outcome.
   */
  data class Inconclusive(val why: String) : IosHealthVerdict

  /**
   * The device recorded a revert during this push: it accepted the install and then discarded it, so the
   * screen still runs the compiled body. [reason] carries [IOS_DEVICE_REVERT_MARKER] so the caller's
   * `FastDecision.COPY -> Failed` arm prints the revert head rather than calling it a rejection.
   */
  data class Reverted(val reason: String) : IosHealthVerdict

  /**
   * The device contained a reload-attributed crash during this push. The reload is installed and live, so
   * this never downgrades the outcome; it is a `quiet` [note] under [IOS_DIAGNOSTIC_NOTE_HEAD].
   */
  data class Contained(val note: String) : IosHealthVerdict
}

/**
 * The delta arm's health-ledger read: the socket arm's question, asked after a delta was acknowledged as
 * installed. Reads the port from the app's `Documents` (the delta arm never needed a socket), polls
 * `0x1D` and hands the answer to [iosHealthVerdict]. Every failure is a named [IosHealthVerdict.Silent];
 * only a positive ledger report changes an outcome. Timed as [IosStage.SETTLE], like the socket arm.
 */
private fun iosDeltaLedgerVerdict(
  documents: File,
  shippedAtUnixMs: Long,
  stages: IosStageClock,
  reloadHealth: (Int) -> IosReloadHealth?,
): IosDeltaLedgerRead {
  val port = iosDeltaPortOrNull(documents)
    ?: return IosDeltaLedgerRead(
      IosHealthVerdict.Silent("the app's Documents holds no delta port file, so there is no ledger to read"),
      null,
    )
  val health = runCatching { stages.time(IosStage.SETTLE) { reloadHealth(port) } }.getOrNull()
  return IosDeltaLedgerRead(iosHealthVerdict(health, shippedAtUnixMs), health)
}

/**
 * The delta arm's one ledger read, kept whole. [verdict] is what the arm acts on; [health] is the same
 * reply undecoded, carried out because the session record's third admission needs the ledger's
 * cumulative `revertedCount` as of this install ([iosSessionLiveDecls]). A second poll would be a
 * different moment.
 *
 * @property health `null` whenever the device could not be read, exactly the state in which no session
 *   record may be written.
 */
private data class IosDeltaLedgerRead(val verdict: IosHealthVerdict, val health: IosReloadHealth?)

/** The app's reload-server port as its own `Documents` publishes it, or `null`. */
internal fun iosDeltaPortOrNull(documents: File): Int? =
  File(documents, HOTSWAN_PORT_FILE_NAME)
    .takeIf { it.isFile }
    ?.let { runCatching { it.readText() }.getOrNull() }
    ?.let { parseIosServerPort(it) }

/**
 * The session record a delta ship may write, or `null`: [iosSessionInstallsOrNull] plus one admission
 * the socket arm does not need.
 *
 * The socket arm's `Applied` survived [verifyPushLanded], a per-key statement. The delta wire has none:
 * `delta-installed` says only that at least one body reached the registry, and
 * `HotSwanBlocks.installNative` can refuse one key and take the rest. Recording a refused key as
 * "already live" would be a stale screen on the next save, so this uses the device's monotone install
 * counter: it rises once per accepted install and the entry calls `installNative` once per carried
 * declaration, so `after - before == carried.size` means the device took all of them. Exact rather than
 * `>=`, since a concurrent writer also moves the counter. An unreadable end gives `null`, so the next
 * save carries the keys again.
 */
internal fun iosDeltaSessionInstallsOrNull(
  documents: File,
  imageId: String?,
  health: IosReloadHealth?,
  carried: List<String>,
  fingerprints: Map<String, String>,
  installsBefore: Long?,
  installsAfter: Long?,
  additions: Map<String, String> = emptyMap(),
): IosSessionInstalls? {
  if (installsBefore == null || installsAfter == null) return null
  if (installsAfter - installsBefore != carried.size.toLong()) return null
  return iosSessionInstallsOrNull(
    imageId = imageId,
    containerStamp = iosContainerLaunchStamp(documents),
    health = health,
    keys = carried,
    fingerprints = fingerprints,
    additions = additions,
  )
}

/**
 * `declKey -> fp` of the declarations a delta added: the candidate's additions whose bare name the
 * compile carried. Recorded with the session so the next save can tell when one of them moved.
 */
internal fun iosCarriedAdditionFingerprints(candidate: IosDeltaCandidate?, carriedAbsent: Set<String>): Map<String, String> {
  if (candidate == null) return emptyMap()
  return candidate.added
    .filter { it.substringBefore('(').trim() in carriedAbsent }
    .mapNotNull { key -> candidate.fingerprints[key]?.let { key to it } }
    .toMap()
}

/**
 * The app's composition has stopped: what the ledger says when none of its recomposers runs.
 * [byThisPush] when the contained crash is this push's own (stamped after it): the new code threw in a
 * coroutine, and a full reload would only run it again, so the save stands and says what to fix.
 * Otherwise the composition stopped before this push, which then cannot reach the screen, and the full
 * reload restarts it.
 */
internal data class IosCompositionStopped(val byThisPush: Boolean, val message: String)

/**
 * [IosCompositionStopped] from one ledger read, or null while a recomposer runs
 * (or when the runtime does not say). A `LaunchedEffect`'s coroutine is a child of the recomposer's effect job, so a throw there that
 * the backstop contains still shuts the recomposer down.
 */
internal fun iosCompositionStopped(health: IosReloadHealth?, pushSentAtUnixMs: Long): IosCompositionStopped? {
  if (health?.runningRecomposers != 0L) return null
  val key = health.lastContainedKey
  val containedAt = health.lastContainedAtUnixMs
  return if (containedAt != null && containedAt >= pushSentAtUnixMs) {
    IosCompositionStopped(
      byThisPush = true,
      message = "this reload's code threw ${key ?: "an exception"} in a coroutine it started, and Compose stopped the " +
        "app's composition when it did, so nothing on screen updates until it restarts. Fix the throw and save: " +
        "that save restarts the composition with a full reload",
    )
  } else {
    IosCompositionStopped(
      byThisPush = false,
      message = "the app's composition has stopped" +
        (key?.let { " (Compose shut it down after the app contained $it)" } ?: "") +
        ", so no instant reload can reach the screen; the full reload restarts it",
    )
  }
}

/**
 * A containment that landed after the last ledger read of this app process, as a note for the save that
 * reads next, or null.
 *
 * A save reads the ledger once, after its push, and attributes only what is stamped after that push. A
 * coroutine the new code started can throw later (a `LaunchedEffect` that suspends first), after the
 * read. The backstop contains it and says so only in the device log; the next read of the same process
 * sees the count grown under a stamp older than its own push, so it is reported then as an earlier
 * reload's. It does not claim that reload is live: the device may have reverted it since.
 */
internal fun iosLateContainmentNote(
  previous: IosLedgerSeen?,
  health: IosReloadHealth?,
  launchStamp: Long,
  pushSentAtUnixMs: Long,
): String? {
  if (previous == null || health == null || launchStamp <= 0L || previous.launchStamp != launchStamp) return null
  val grew = health.containedCount - previous.containedCount
  val at = health.lastContainedAtUnixMs ?: return null
  if (grew <= 0 || at >= pushSentAtUnixMs) return null
  return "after an earlier reload of this app was reported, the app CONTAINED $grew crash(es) attributed to it" +
    (health.lastContainedKey?.let { " ($it)" } ?: "") +
    ": HotSwan kept the process alive, but that code path threw. Look at what that reload changed, and " +
    "rebuild + relaunch if the app behaves oddly." +
    iosContainmentPressureSuffix(health)
}

/** [iosLateContainmentNote] for the ledger read a save just made, which is then remembered for the next read. */
internal fun takeIosLateContainmentNote(documents: File, health: IosReloadHealth?, pushSentAtUnixMs: Long): String? {
  val launchStamp = iosContainerLaunchStamp(documents)
  val late = iosLateContainmentNote(iosLedgerSeenOrNull(documents.path), health, launchStamp, pushSentAtUnixMs)
  if (health != null && launchStamp > 0L) {
    keepIosLedgerSeen(documents.path, IosLedgerSeen(launchStamp, health.containedCount))
  }
  return late
}

/**
 * The " (N of M this reload…)" tail for a containment message, or `""` when the device did not send the
 * per-epoch figures (an older runtime, or an epoch that contained nothing). Loud only near the limit:
 * below half the budget a containment is the developer's own exception on a live path and a relaunch
 * fixes nothing. At or past half, the next throws are close to exhausting the loop guard, and past it the
 * backstop stops masking and the app aborts.
 */
internal fun iosContainmentPressureSuffix(health: IosReloadHealth): String {
  if (health.containBudget <= 0 || health.containsThisEpoch <= 0) return ""
  val near = health.containsThisEpoch * 2 >= health.containBudget
  return " (${health.containsThisEpoch} of ${health.containBudget} contained since this reload" +
    if (near) {
      "; past ${health.containBudget} the backstop stops masking and the app ABORTS — relaunch to reset it)"
    } else {
      ")"
    }
}

/**
 * The unsaveable-state note, or null when everything this app holds round-trips.
 *
 * `HotSwanStateCodec.canBeSaved` returns `true` unconditionally (rejecting there would crash the
 * composition), so the real filter is `encode`, whose `else` branch writes `T_NULL`, which restores as
 * the `init()` default on the next warm restart. The device reports this only in its own log.
 *
 * A level, not an event, so there is no timestamp comparison: the count is the codec's current number of
 * distinct drop kinds, re-published on every save tick. It reports on every reload while non-zero, worded
 * as a standing property of the app's state rather than something this reload did.
 */
internal fun iosUnsaveableStateNote(health: IosReloadHealth?): String? {
  val kinds = health?.unsaveableStateKinds ?: 0
  if (kinds <= 0) return null
  return "this app holds $kinds kind(s) of state HotSwan cannot save. That state is written as null and " +
    "comes back as its `init()` default after the next warm restart (the full reload), so it will look " +
    "reset — the instant and delta tiers do not save at all and are unaffected. The reload did not cause " +
    "this and nothing is broken; it is a standing property of what those slots hold. The device log names " +
    "each one with its slot path."
}

/**
 * The state-loss note, or null when this reload caused none.
 *
 * The shape gate can keep an edit whose slot shape moved (Compose held no caught error) by resetting the
 * group, which resets that composable's own `remember`s and every `remember` in what it composes. The
 * device logs it (`HOTSWAN reload KEPT … Its group was also bashed`), and this reports it beside the
 * success. Not an [IosHealthVerdict] arm: the edit is on screen, so the outcome is not downgraded.
 *
 * Attribution uses the same wall-clock rule as [iosHealthVerdict], with the same weakness: a device clock
 * behind the host's reads as "not this reload", the safe direction (a missed note, never an invented
 * loss). `stateResetCount` reads 0 on runtimes older than the field.
 */
internal fun iosStateResetNote(health: IosReloadHealth?, pushSentAtUnixMs: Long): String? {
  if (health == null || health.stateResetCount <= 0) return null
  val at = health.lastStateResetAtUnixMs ?: return null
  if (at < pushSentAtUnixMs) return null
  return "the edit IS on screen, but applying it RESET THIS COMPOSABLE'S STATE" +
    (health.lastStateResetKey?.let { " ($it)" } ?: "") +
    " — its slot shape moved, so the group was bashed and its own `remember`s, plus every `remember` in " +
    "what it composes, were re-initialised. State in its CALLER is untouched. Nothing is wrong with the " +
    "reload; this is the price the gate paid to land it, and it is said here because the device said it " +
    "only in its own log."
}

/**
 * Reads [health] as a verdict about the push sent at [pushSentAtUnixMs].
 *
 * Attribution is by timestamp, not by counter delta: the counters are cumulative for the app's life, so
 * "non-zero" would block the fast path forever after one revert, and a before/after delta would cost a
 * second round trip on every reload. The device stamps each event with wall-clock unix millis, and an iOS
 * simulator shares the host's clock. A count without a stamp is [IosHealthVerdict.Inconclusive], and an
 * event stamped before this push belongs to another push, since attributing it here would send the user
 * to relink for an edit that applied.
 */
internal fun iosHealthVerdict(health: IosReloadHealth?, pushSentAtUnixMs: Long): IosHealthVerdict {
  if (health == null) {
    return IosHealthVerdict.Silent(
      "the device did not answer the 0x1D health poll — unreachable, timed out, or a runtime older than " +
        "that frame",
    )
  }
  val revertedAt = health.lastRevertedAtUnixMs
  if (health.revertedCount > 0 && revertedAt != null && revertedAt >= pushSentAtUnixMs) {
    return IosHealthVerdict.Reverted(
      "the app installed this reload and then REVERTED it: it was applied and then discarded on device" +
        (health.lastRevertedKey?.let { " ($it)" } ?: "") +
        " because the interpreted body did not reproduce the compiled one faithfully, which would have " +
        "corrupted the composition's remembered state. Your edit is NOT on screen; this build does the " +
        "full reload instead, which applies it.",
    )
  }
  val containedAt = health.lastContainedAtUnixMs
  if (health.containedCount > 0 && containedAt != null && containedAt >= pushSentAtUnixMs) {
    return IosHealthVerdict.Contained(
      "the instant reload was installed, but the app then CONTAINED a crash attributed to it" +
        (health.lastContainedKey?.let { " ($it)" } ?: "") +
        " — HotSwan kept the process alive, so the app is still running, but that code path threw. The " +
        "reload IS live; look at the edited composable's own logic, and rebuild + relaunch if the app " +
        "behaves oddly." +
        // The pressure, when the device sent it. `containedCount` is cumulative and says nothing about
        // proximity to the abort; this is the per-epoch figure the loop guard measures. A relaunch resets
        // the epoch, which is why it is the remedy named here and not for a lone containment.
        iosContainmentPressureSuffix(health),
    )
  }
  // The device answered, and no stamped event belongs to this push. A stamp older than this push is
  // another push's event, but a count with no stamp cannot be placed either way, and grading that `Clean`
  // would let a real revert read as all-clear.
  val unstamped = buildList {
    if (health.revertedCount > 0 && revertedAt == null) add("${health.revertedCount} revert(s)")
    if (health.containedCount > 0 && containedAt == null) add("${health.containedCount} containment(s)")
  }
  if (unstamped.isNotEmpty()) {
    return IosHealthVerdict.Inconclusive(
      "the device reports ${unstamped.joinToString(" and ")} with no timestamp, so they cannot be placed " +
        "before or after this push — this runtime predates the stamped ledger",
    )
  }
  return IosHealthVerdict.Clean
}

/** Read a single `[type:1][size:4 BE][payload]` `0x1C` response frame off [input] and decode it. */
private fun readOpStreamResponseFrame(input: InputStream): Messages.OpStreamReloadResponse {
  val data = DataInputStream(input)
  val type = data.readByte()
  require(type == Protocol.FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE) {
    "unexpected response frame type 0x${type.toInt().and(0xFF).toString(16)}"
  }
  val size = data.readInt() // big-endian, matches Protocol.buildFrame
  require(size in 0..(64 * 1024 * 1024)) { "response frame too large: $size" }
  val payload = ByteArray(size)
  data.readFully(payload)
  return Protocol.decodeOpStreamReloadResponseFromPayload(payload)
}

/**
 * Minimal tolerant JSON reader, just enough for the op-stream manifest (objects, arrays, strings, ints,
 * bools, null). Returns `Map<String,Any?>` | `List<Any?>` | `String` | `Long` | `Boolean` | `null`.
 * Hand-rolled like the manifest writer ([OpStreamManifestWriter]): kotlinx-serialization is only an
 * `implementation` dependency of `:protocol`, so it is not on this module's classpath. Throws on
 * malformed input.
 */
internal object MiniJson {
  fun parse(text: String): Any? {
    val cursor = Cursor(text)
    val value = cursor.readValue()
    cursor.skipWhitespace()
    require(cursor.atEnd()) { "trailing content at index ${cursor.index}" }
    return value
  }

  private class Cursor(private val s: String) {
    var index = 0
      private set

    fun atEnd(): Boolean = index >= s.length

    fun skipWhitespace() {
      while (index < s.length && s[index].isWhitespace()) index++
    }

    fun readValue(): Any? {
      skipWhitespace()
      require(index < s.length) { "unexpected end of input" }
      return when (s[index]) {
        '{' -> readObject()
        '[' -> readArray()
        '"' -> readString()
        't', 'f' -> readBoolean()
        'n' -> readNull()
        else -> readNumber()
      }
    }

    private fun readObject(): Map<String, Any?> {
      expect('{')
      val map = LinkedHashMap<String, Any?>()
      skipWhitespace()
      if (peek() == '}') {
        index++
        return map
      }
      while (true) {
        skipWhitespace()
        val key = readString()
        skipWhitespace()
        expect(':')
        map[key] = readValue()
        skipWhitespace()
        when (nextOrFail()) {
          ',' -> index++
          '}' -> {
            index++
            return map
          }
          else -> error("expected ',' or '}' at index $index")
        }
      }
    }

    private fun readArray(): List<Any?> {
      expect('[')
      val list = ArrayList<Any?>()
      skipWhitespace()
      if (peek() == ']') {
        index++
        return list
      }
      while (true) {
        list.add(readValue())
        skipWhitespace()
        when (nextOrFail()) {
          ',' -> index++
          ']' -> {
            index++
            return list
          }
          else -> error("expected ',' or ']' at index $index")
        }
      }
    }

    private fun readString(): String {
      expect('"')
      val sb = StringBuilder()
      while (index < s.length) {
        when (val c = s[index++]) {
          '"' -> return sb.toString()
          '\\' -> {
            require(index < s.length) { "dangling escape" }
            when (val esc = s[index++]) {
              '"' -> sb.append('"')
              '\\' -> sb.append('\\')
              '/' -> sb.append('/')
              'n' -> sb.append('\n')
              'r' -> sb.append('\r')
              't' -> sb.append('\t')
              'b' -> sb.append('\b')
              'f' -> sb.append('\u000C')
              'u' -> {
                require(index + 4 <= s.length) { "bad unicode escape" }
                sb.append(s.substring(index, index + 4).toInt(16).toChar())
                index += 4
              }
              else -> error("bad escape \\$esc")
            }
          }
          else -> sb.append(c)
        }
      }
      error("unterminated string")
    }

    private fun readNumber(): Any {
      val start = index
      while (index < s.length && (s[index].isDigit() || s[index] in "+-.eE")) index++
      val token = s.substring(start, index)
      require(token.isNotEmpty()) { "number expected at index $start" }
      return if (token.any { it == '.' || it == 'e' || it == 'E' }) token.toDouble() else token.toLong()
    }

    private fun readBoolean(): Boolean = when {
      s.startsWith("true", index) -> {
        index += 4
        true
      }
      s.startsWith("false", index) -> {
        index += 5
        false
      }
      else -> error("invalid literal at index $index")
    }

    private fun readNull(): Any? {
      require(s.startsWith("null", index)) { "invalid literal at index $index" }
      index += 4
      return null
    }

    private fun peek(): Char {
      skipWhitespace()
      return nextOrFail()
    }

    private fun nextOrFail(): Char {
      require(index < s.length) { "unexpected end of input" }
      return s[index]
    }

    private fun expect(c: Char) {
      skipWhitespace()
      require(index < s.length && s[index] == c) { "expected '$c' at index $index" }
      index++
    }
  }
}
