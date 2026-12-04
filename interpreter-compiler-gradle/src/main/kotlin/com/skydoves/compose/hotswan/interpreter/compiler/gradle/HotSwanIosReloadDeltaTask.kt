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
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Builds the compiler-generated install entry into a per-file dynamic-cache reload delta and relocates it against the
 * packaged bundle.
 *
 * The delta replaces the full framework relink on the inner loop. Because the compilation unit is the generated entry
 * file, its cost tracks the number of carried declarations rather than the size of the edited file.
 *
 * What gets cached is the entry file, not the edited one: the compiler deep-copies each carried composable's lowered
 * body under `hotswanInstallDeltaV1()`, so that one generated file holds the new code and the symbol the runtime
 * `dlsym`s (see [IosDeltaEntry]). The task therefore takes the declarations to carry ([installDecls]), the same value
 * the app module's compile received as `deltaInstallDecls`, not a file path.
 *
 * Relocation is mandatory: a delta records absolute cache paths, and loaded unrelocated into a relocated bundle it
 * pulls in a second copy of the whole Kotlin world and kills the process at the first call. So the rewrite runs on
 * every delta and asserts nothing survived.
 *
 * The reload leg builds its delta itself through [buildIosReloadDelta]; this task is the same build run by name. It
 * never fails on a missing input: both missing declarations and a missing cache closure are named refusals
 * ([iosReloadDeltaRefusal]); a refusal deletes the previous artifact at the well-known path, so nothing can load a
 * stale delta; it records its own cost ([recordIosReloadDeltaStage]); and it declines when the running app could not
 * load a delta after a warm restart, re-reading the app container's `Documents` ([keepIosDeltaTargetDocuments],
 * [iosDeltaSupersededRefusalFor]).
 */
@DisableCachingByDefault(because = "Builds against the shared cache closure and reads the running app's container, neither a tracked input; the delta is not a declared output")
public abstract class HotSwanIosReloadDeltaTask : HotSwanIosNativeCacheTask() {

  /**
   * The subject keys (`"<fqName>(<paramTypeFqNames>)"`) this delta carries, in install order: the same value the app
   * module's compile was given as `deltaInstallDecls`.
   *
   * An input, so changing which declarations ride the delta re-runs the build even when the klib is unchanged. Empty is
   * refused: a delta that installs nothing would be refused at load, on the device.
   */
  @get:Input
  public abstract val installDecls: ListProperty<String>

  /** Where the relocated, signed delta is written. */
  @get:Internal
  public abstract val outputDelta: RegularFileProperty

  /** Sub-directory of `Frameworks` the packaged cache closure lives in. */
  @get:Input
  @get:Optional
  public abstract val cacheSubdirectory: Property<String>

  /** Codesign identity; `-` is the ad-hoc identity the simulator accepts. */
  @get:Input
  @get:Optional
  public abstract val signingIdentity: Property<String>

  /**
   * Builds the delta and records its duration for the reload task, whatever the outcome.
   *
   * The cost is recorded under this task's own Gradle path and picked up by [HotReloadIosTask]'s stage line as
   * `delta=`. The `finally` also covers a throw: a failed build still spent the time (the same argument [IosStageClock]
   * makes).
   *
   * It also records which declarations it compiled: the reload task's coverage gate asks "is every declaration this
   * edit moved one the image carries?", and the answer must come from the task that actually ran `konanc`, not from a
   * second read of `-PhotswanIosDeltaDecls`. [recordIosReloadDeltaStage] blanks it when nothing was produced. See
   * [IosDeltaStageRecord].
   */
  @TaskAction
  public fun buildDelta() {
    val startedNanos = System.nanoTime()
    var producedBytes: Long? = null
    // Read before the build, so a throw inside `produceDelta` still reports the set it was building for.
    val carried = installDecls.getOrElse(emptyList())
    try {
      producedBytes = produceDelta()
    } finally {
      recordIosReloadDeltaStage(
        path,
        (System.nanoTime() - startedNanos) / 1_000_000L,
        producedBytes,
        carried,
      )
    }
  }

  /** The build proper. Returns the produced artifact's size, or `null` when nothing was produced. */
  private fun produceDelta(): Long? {
    // Consumed first, before the cheap refusals below, so the token is consumed on every run of this task and a stale
    // answer lasts at most one build. Every uncertainty in [iosDeltaSupersededRefusalFor] answers "build". When the
    // task is run by name nothing else asks this question; on the reload leg [iosDeltaRouteFor] asks it earlier by
    // reading the container it is about to ship into.
    val superseded = iosDeltaSupersededRefusalFor(path)
    // The borrow decision, made once before anything is built: the driver, the relocation name set and the
    // `-Xadd-cache` collision check must agree on which topology this delta lives in. See [IosBorrowedTopology] and
    // [HotReloadIosTask.buildIosReloadDeltaNow].
    val topology = iosDeltaTopologyFor(
      registryDir = topologyRegistry.orNull?.asFile,
      ownCacheRoot = cacheRoot.get().asFile,
      ownKlib = appKlibFiles.files.firstOrNull { it.exists() },
      ownKlibFiles = klibFiles.files,
      ownStubFrameworkDir = stubFrameworkDir.orNull?.asFile,
    )
    topology.borrowedFrom?.let { logger.quiet(iosBorrowedTopologyNote(it)) }
    return buildIosReloadDelta(
      decls = installDecls.get(),
      cacheRoot = topology.cacheRoot,
      stubFrameworkDir = topology.stubFrameworkDir,
      relocated = outputDelta.get().asFile,
      subdir = cacheSubdirectory.orNull ?: IosCacheRelocation.DEFAULT_SUBDIR,
      signingIdentity = signingIdentity.orNull ?: "-",
      alreadyRefused = superseded,
      newDriver = { newDeltaDriver(topology) },
      quiet = { logger.quiet(it) },
    )
  }
}

/**
 * Builds one reload delta, as a function rather than a task action.
 *
 * [HotReloadIosTask] calls this from inside [iosDeltaRouteFor], after every refusal that does not need the artifact has
 * passed, so a save the socket path applies spends nothing on it. Nothing here touches a `Task`, a `Project` or
 * Gradle's execution graph; both callers pass resolved values and a driver from the single [iosDynamicCacheDriver]
 * construction, so the two paths cannot drift.
 *
 * @param alreadyRefused a refusal the caller already established (the standalone task's supersession check). Consulted
 *   after [iosReloadDeltaRefusal] only for message order: "you named nothing" and "the app was never built for this"
 *   are cheaper to fix and cost no `konanc` time, so they speak first.
 * @return the produced artifact's size, or `null` when nothing was produced, in which case the well-known path is
 *   guaranteed empty.
 */
@Suppress("LongParameterList", "ReturnCount")
internal fun buildIosReloadDelta(
  decls: List<String>,
  cacheRoot: File,
  stubFrameworkDir: File?,
  relocated: File,
  subdir: String,
  signingIdentity: String,
  alreadyRefused: String?,
  newDriver: () -> IosDynamicCacheDriver,
  quiet: (String) -> Unit,
  /** [IosCachePurpose.UNIT_RELOAD] for a resident unit's klib; the module's own klib builds under RELOAD. */
  purpose: IosCachePurpose = IosCachePurpose.RELOAD,
): Long? {
  val layout = IosDynamicCacheLayout(cacheRoot)
  // The stub binaries are relocated with the caches, as in the packaging step: a delta binds to a host-framework stub
  // by absolute build path just like a cache does.
  val cacheNames = (
    IosDynamicFrameworkPackaging.cacheDylibsOf(layout) +
      IosDynamicFrameworkPackaging.stubBinariesOf(stubFrameworkDir)
    ).map { it.name }.toSet()

  (iosReloadDeltaRefusal(decls, cacheNames, layout.deps.path, layout.app.path) ?: alreadyRefused)
    ?.let { refusal ->
      // Fail closed: a reload that carries nothing must not leave the previous reload's delta at the well-known path
      // for a later consumer to load and call a success.
      val discarded = discardStaleIosReloadDelta(relocated)
      // `quiet`, not `lifecycle`: the IDE runs Gradle with `-q`, which drops everything below QUIET, and this is the
      // line `iosDeltaRouteFor`'s note tells the reader to look for.
      quiet(
        "HotSwan iOS: no reload delta produced — $refusal" +
          if (discarded) " (the previous reload's delta was discarded)" else "",
      )
      return null
    }

  // Fail closed on failure too. `newDriver().buildDelta()` (a konanc failure), `relocate` (`install_name_tool` failing,
  // or a residual build-directory reference) and `sign` can all throw, and each could otherwise leave a wrong file
  // where the next tier looks: an old delta, an unrelocated one (which loads a second Kotlin world) or an unsigned one.
  // None of those is distinguishable from a good delta by its path.
  //
  // So the stale artifact is removed first and the new one is built under `.staging/`, invisible to anything reading
  // the well-known path. The rename is the commit point: only an image that relocated, signed and passed
  // [iosReloadDeltaAbsence] ever appears there. Since this runs inside the reload task's fallback arm just before the
  // routing decision reads the artifact, the published path only ever holds an image this call committed.
  val staging = iosReloadDeltaStagingFile(relocated)
  discardStaleIosReloadDelta(relocated)
  discardStaleIosReloadDelta(staging)
  staging.parentFile?.mkdirs()
  relocated.parentFile?.mkdirs()

  // A delta that cannot be built is a fallback, never a red build: it is an optional accelerator, and the reload falls
  // back to the warm restart. For example `konanc -Xfile-to-cache` fails on a composable whose body reads a top-level
  // `val` declared in its own file ("No file for [ File '…/hotswanInstallDeltaV1.kt' <- … ]").
  val built = runCatching {
    val delta = newDriver().buildDelta(purpose)
    delta.copyTo(staging, overwrite = true)
    val rewrites = IosMachOTools.relocate(listOf(staging), cacheNames, subdir)
    IosMachOTools.sign(staging, signingIdentity)
    // The artifact is the deliverable, so its presence is asserted: a `copyTo` onto a full disk or a relocation that
    // wrote a truncated image would otherwise report success with nothing loadable at the path.
    iosReloadDeltaAbsence(staging)?.let { throw GradleException("HotSwan iOS: $it") }
    Files.move(
      staging.toPath(),
      relocated.toPath(),
      StandardCopyOption.ATOMIC_MOVE,
      StandardCopyOption.REPLACE_EXISTING,
    )
    rewrites
  }.getOrElse { failure ->
    discardStaleIosReloadDelta(staging)
    discardStaleIosReloadDelta(relocated)
    // `quiet` for the reason above: a `konanc` failure is the likeliest failure, and the developer must see that a
    // delta was attempted and why it did not build.
    quiet("HotSwan iOS: no reload delta produced — ${iosReloadDeltaBuildFailureReason(failure)}")
    return null
  }
  // `quiet` too: otherwise a reload that built a delta the router then declined would show no evidence the tier did
  // anything, which reads as "the tier is not wired".
  quiet(
    "HotSwan iOS: reload delta ${relocated.name} ${relocated.length()} B carrying ${decls.size} " +
      "declaration(s), $built image(s) relocated to @rpath/$subdir, 0 residual build-directory references",
  )
  return relocated.length()
}

/**
 * Why a delta build failed, phrased as a fallback note: one line, the cause's own words kept, bounded so the reload's
 * real outcome stays visible. A note has to carry its own diagnosis, unlike a throw with a stack trace. Pure.
 */
internal fun iosReloadDeltaBuildFailureReason(failure: Throwable): String {
  val message = generateSequence(failure) { it.cause }
    .mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
    .firstOrNull()
    ?: failure::class.simpleName.orEmpty().ifEmpty { "an unknown failure" }
  val head = message.lineSequence().first().take(IOS_DELTA_FAILURE_REASON_LIMIT)
  // The first line is often not where the answer is: a `check(...)` message can put a long prose hint first and append
  // `konanc`'s output after it, so truncating to the head would cut the compiler's `error: …` away. The tail is carried
  // too (where a compiler puts its errors), only when it adds something, and still bounded.
  val tail = message.lineSequence()
    .drop(1)
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .filter { it.startsWith("error:") || it.startsWith("exception:") || it.contains("Exception") }
    .distinct()
    .take(IOS_DELTA_FAILURE_DIAGNOSTIC_LINES)
    .joinToString(" / ")
    .take(IOS_DELTA_FAILURE_REASON_LIMIT)
  val diagnosed = if (tail.isEmpty()) head else "$head — compiler said: $tail"
  return "it could not be built: $diagnosed. The reload falls back to the full leg, which applies every " +
    "change; nothing was left at the delta path."
}

/** How many compiler diagnostic lines accompany the head. Enough to name a cause, not a screenful. */
private const val IOS_DELTA_FAILURE_DIAGNOSTIC_LINES: Int = 3

/** One line of cause, not a screenful: the reload's own verdict must stay readable next to it. */
private const val IOS_DELTA_FAILURE_REASON_LIMIT: Int = 400

/** Mirrors `InterpreterCompilerGradlePlugin.PROP_IOS_DELTA_DECLS`, for the messages only. */
private const val PROP_IOS_DELTA_DECLS = "hotswanIosDeltaDecls"

/**
 * The delta's well-known path, relative to the target's dynamic-cache root: the one string the producer
 * ([HotSwanIosReloadDeltaTask.outputDelta]) and the consumer ([HotReloadIosTask.deltaFile]) are both set from. A shared
 * constant because the two are wired at different call sites, and a drift would not fail anything: the consumer would
 * silently never find an artifact.
 */
internal const val IOS_RELOAD_DELTA_RELATIVE_PATH: String = "reload-out/hotswan-reload-delta.dylib"

/**
 * The delta-to-reload task wiring as a value: the delta task, the reload task it is attached to, and the key their cost
 * hand-off uses. Built by [InterpreterCompilerGradlePlugin.iosDeltaReloadGraphEdge], which owns the reasoning.
 */
internal data class IosDeltaGraphEdge(
  val deltaTaskName: String,
  val reloadTaskName: String,
  val stageKey: String,
)

/**
 * Why this reload carries no delta, or `null` when one can be built.
 *
 * Neither condition is a build error:
 *  - no declarations named: the normal state of every reload until routing decides an edit can be carried by a delta;
 *  - no cache closure: the app was not built with the dynamic-cache topology, so it could not load a delta anyway.
 *
 * Throwing for either would turn a working reload into a failing build, so the reload proceeds and the reason is named.
 * Pure; the caller owns the discard and the logging.
 */
internal fun iosReloadDeltaRefusal(
  installDecls: List<String>,
  cacheDylibNames: Set<String>,
  depsPath: String,
  appPath: String,
): String? = when {
  installDecls.isEmpty() ->
    // Normally the derivation declining rather than a missing flag: `IosDeltaDeclsValueSource` has already logged its
    // reason one line above. The property is still named as the manual override, which wins when set.
    "no declarations were named for it, and none could be derived from what changed (the line above " +
      "says why). You can always name them yourself with " +
      "-P$PROP_IOS_DELTA_DECLS=<fqName>(<paramTypeFqNames>)[;…] — the SAME value the app module's " +
      "compile receives as `${IosDeltaEntry.OPTION_KEY}`, since that is what makes the compiler " +
      "generate the install entry a delta is built from."

  cacheDylibNames.isEmpty() ->
    "no dynamic caches under $depsPath / $appPath. A delta built without them could not be " +
      "relocated, and an unrelocated delta loads a second copy of the Kotlin world and kills the " +
      "process at the first call. $IOS_DYNAMIC_CACHE_SETUP_SENTENCE"

  else -> null
}

/**
 * Why the produced image may not be shipped, or `null` when it may.
 *
 * [iosReloadDeltaRefusal] asks whether a delta can be attempted; this asks whether what `konanc` wrote is a usable
 * delta, judged from the image's own undefined-symbol table (`nm -u`) rather than the exit code:
 *  1. It imports no `HotSwanBlocks.installNative`, so it installs nothing. That is what the compiler emits when it
 *     refuses to carry a declaration (`DeltaInstallEntryInjector`'s file-local reference gate, which cannot report an
 *     `ERROR` because it runs inside the app module's own compile). Without this check the empty image would ship and
 *     the device would report it after a push and an ack.
 *  2. It imports `kotlin.internal.throwIrLinkageError`, so some reference was not resolved. Kotlin/Native's partial
 *     linkage replaces an unresolvable reference with a throwing stub instead of failing (typically a body calling a
 *     same-file `private @Composable`), and the image would throw on the first render.
 *
 * An unreadable `nm` is the same refusal: the image cannot be shown to be sound. Pure; the caller owns the throw and
 * the discard.
 */
internal fun iosReloadDeltaImageRefusal(nmSucceeded: Boolean, nmOutput: String): String? {
  if (!nmSucceeded) {
    return "the reload delta's undefined-symbol table could not be read (`nm -u` failed), so nothing " +
      "shows whether the image installs anything or carries an unresolved reference. Refusing it: the " +
      "reload falls back to the full leg, which applies every change."
  }
  val lines = nmOutput.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
  lines.firstOrNull { IosDeltaEntry.NM_LINKAGE_STUB_MARK in it }?.let { stub ->
    return "the reload delta imports `$stub`, which Kotlin/Native only emits when it could not resolve a " +
      "reference in the copied body and replaced it with a throwing stub. The commonest cause is a body " +
      "that reads or calls a `private` declaration of its own file — a delta is a separate image and " +
      "cannot see one. The image would install and then throw on the first render, so it is refused and " +
      "the reload takes the full leg, which applies every change."
  }
  if (lines.none { it.startsWith(IosDeltaEntry.NM_INSTALL_NATIVE_PREFIX) }) {
    return "the reload delta imports no `HotSwanBlocks.installNative`, so its entry installs NOTHING — " +
      "the compiler refused every declaration it was asked to carry. The build log says which and why " +
      "(`[HotSwan v2] reload delta cannot carry`). The reload takes the full leg, which applies every " +
      "change."
  }
  return null
}

/**
 * Deletes a delta this reload is not replacing; returns whether there was one. The path is well known and stable, so
 * the only thing that distinguishes today's delta from an older one is that a reload which built none removed it.
 */
internal fun discardStaleIosReloadDelta(delta: File): Boolean = delta.isFile && delta.delete()

/**
 * Where a delta is built before it is published: a sibling directory, same file name.
 *
 * The well-known path is what a consumer `dlopen`s, so nothing half-built may appear there: the delta is assembled here
 * and renamed onto the real path only once it has relocated, signed and passed [iosReloadDeltaAbsence].
 *  - The basename is identical, because relocation derives `@rpath/<subdir>/<basename>` from it; a `<name>.staging`
 *    file would change every rewrite and the delta's own `install_name`.
 *  - It is a sibling, hence on the same filesystem, so the move is atomic rather than a copy a reader can catch
 *    halfway.
 */
internal fun iosReloadDeltaStagingFile(delta: File): File =
  File(File(delta.parentFile, IOS_RELOAD_DELTA_STAGING_DIR), delta.name)

/** Dot-prefixed so it is skipped by the bundle-packaging globs, which take whole directories. */
private const val IOS_RELOAD_DELTA_STAGING_DIR = ".staging"

/**
 * Why a produced delta is not a usable artifact, or `null` when it is there.
 *
 * Existence and size catch a write that never happened; the Mach-O magic catches one that produced something `dlopen`
 * will not accept. `CF FA ED FE` is `MH_MAGIC_64` little-endian (every arm64/x86_64 simulator image); a fat archive
 * (`CA FE BA BE`) is not accepted, since `konanc -p dynamic_cache` emits a single-architecture image. Pure.
 */
internal fun iosReloadDeltaAbsence(delta: File): String? = when {
  !delta.isFile -> "the reload delta was reported built but ${delta.path} does not exist."
  delta.length() == 0L -> "the reload delta at ${delta.path} is empty."
  !delta.readNBytes4().contentEquals(MACH_O_64_MAGIC_LE) ->
    "the reload delta at ${delta.path} is not a 64-bit Mach-O image."

  else -> null
}

/** `MH_MAGIC_64`, little-endian: the first four bytes of every simulator dylib. */
private val MACH_O_64_MAGIC_LE = byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte())

/** The first four bytes, or fewer when the file is shorter; never throws. */
private fun File.readNBytes4(): ByteArray =
  runCatching { inputStream().use { stream -> stream.readNBytes(4) } }.getOrDefault(ByteArray(0))
