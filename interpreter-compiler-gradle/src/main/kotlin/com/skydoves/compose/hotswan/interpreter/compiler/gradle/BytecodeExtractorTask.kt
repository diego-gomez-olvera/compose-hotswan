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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.asm.ClassFileAsmUtils
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.security.MessageDigest

/**
 * Extracts the interpreter's class set from the consumer's Kotlin compile output.
 *
 * Picks every `_INTERP` sibling class emitted by the interpreter compiler plugin, renames it back to
 * its user class name (the runtime `ClassTable` keys on that name), merges in the state the sibling
 * lacks from the original class, and writes the result to [outputDir] keyed by internal name, plus a
 * `manifest.txt` listing every class and a deterministic `buildId`. It also ships the
 * `ComposableSingletons$<File>Kt` classes, writes verbatim user-package classes that have no sibling
 * to [extraUserClassesOutputDir], maintains the cross-module mirror, and detects class shape changes
 * that need a restart.
 *
 * The output is what [HotReloadTask] pushes to the device and what [PackageInterpAssetsTask] packages
 * into the install-time assets.
 *
 * `buildId` is the SHA-256 over the class bytes in internal-name order, so identical bytecode always
 * yields an identical `buildId` and two clean rebuilds produce byte-equal manifests. `HotSwanV2Server`
 * compares the pushed `buildId` with the last one it received.
 */
@DisableCachingByDefault(because = "Reads and rewrites cross-build state kept outside its outputs (the previous build's class shapes, the merge cache) to detect edits that need a restart")
public abstract class BytecodeExtractorTask : DefaultTask() {

  /**
   * The consumer Kotlin compilation's output directories (for example
   * `build/intermediates/built_in_kotlinc/<variant>/compile<Variant>Kotlin/classes` on AGP, or
   * `build/classes/kotlin/main` on kotlin-jvm). Wired in [InterpreterCompilerGradlePlugin.apply].
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val sourceClassDirs: ConfigurableFileCollection

  /**
   * Where the renamed `_INTERP` classes go. Default `<projectDir>/build/hotswan-v2/interp/`. Brought to
   * exactly this build's set on every run ([materialiseExactly]), so classes from an earlier compile
   * never linger.
   */
  @get:OutputDirectory
  public abstract val outputDir: DirectoryProperty

  /**
   * Version written into the manifest, typically the consumer's `project.version`, captured at
   * configuration time so the task never reads `Project` at execution.
   */
  @get:Input
  public abstract val versionName: Property<String>

  /** Suffix that identifies an interpreter-side sibling class. Default `_INTERP`. */
  @get:Input
  public abstract val interpClassSuffix: Property<String>

  /**
   * Verbatim user-package classes that have no `_INTERP` sibling and are not part of the
   * `ComposableSingletons$<File>Kt` ride-along: top-level `object`, `enum class`, `sealed class` and
   * `interface` declarations (plus their nested and synthetic classes), which `shouldEmitSibling`
   * skips (`kind != CLASS`).
   *
   * They ride along with the hot-reload push ([HotReloadTask] reads both dirs) but their bytes are not
   * packaged into the install-time assets ([PackageInterpAssetsTask] ships only their digests). The
   * DEX already has them at install, and registering them at install would create a parallel
   * `<clinit>`-initialized identity that breaks `instanceof` across the ART/interpreter bridge. At
   * runtime the ART class probe ([ClassTable.setArtClassProbe]) skips every one the host class loader
   * can already load, so only genuinely new classes become interpreter-resident.
   *
   * Only classes in a package that holds this module's siblinged code are taken, so shaded library
   * classes are never shipped. `_INTERP` classes, `ComposableSingletons$...` and classes already
   * collected are excluded.
   */
  @get:OutputDirectory
  public abstract val extraUserClassesOutputDir: DirectoryProperty

  /**
   * Cross-build store of original class shapes (default
   * `<projectDir>/build/hotswan-v2/shape-fingerprint/<compilation>.txt`): for each top-level
   * instrumented user class, its `(superName, sorted interfaces)` before `_INTERP` normalization. Read
   * at the start of [extract] (the previous build's shapes), compared with this build's, then
   * overwritten for the next run.
   *
   * `@Internal` on purpose: as an output Gradle could delete it or consider the task up to date, and the
   * compare would never run on an incremental rebuild; as an input its own previous content would feed
   * the up-to-date check. It lives outside [outputDir] so it survives the run. A missing or corrupt
   * store means "no previous build", which never triggers a restart.
   */
  @get:Internal
  public abstract val shapeFingerprintFile: org.gradle.api.file.RegularFileProperty

  /**
   * The compiler's refused-declaration manifests for this module (`build/generated/hotswan-v2/refused-classes`), with
   * their fingerprints. Gathered into [outputDir] as [RefusedDeclarations.FILE_NAME]: the packaging task ships the
   * install-time copy in the APK, and [HotReloadTask] compares a reload's copy with it (#41).
   */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val refusedManifestDir: DirectoryProperty

  /** The module's key in the APK's assets, [PackageInterpAssetsTask.digestIndexNameFor]'s. */
  @get:Input
  @get:Optional
  public abstract val refusedModuleKey: Property<String>

  /**
   * Cross-module mirror (default `<projectDir>/build/hotswan-v2/interp-crossmodule/<compilation>/`):
   * this compilation's emitted user-form classes (the renamed siblings and `ComposableSingletons`
   * classes from [outputDir], plus the [extraUserClassesOutputDir] classes) and the
   * `.emitted-fingerprint.pending` sidecar with their hashes.
   *
   * The application module's `hotReload<V>` aggregates this set from every propagated library module so
   * a cross-module edit (for example a top-level `val`) reaches the device. It is the candidate set,
   * not the push: `HotReloadTask` drops every class the running app process already holds (the
   * committed `emitted-fingerprint/<comp>.txt` named in the sidecar header, plus the app-session check
   * that the record describes that process). See [emitCrossModuleMirror] for why the diff cannot live
   * here.
   *
   * On the app module itself it is a copy of [outputDir] and [extraUserClassesOutputDir], read by
   * `HotReloadTask` only for its sidecar; the app's `hotReload` adds other modules' mirrors to the
   * push, not its own. Brought to exactly this build's set on every run; `.class` files are laid out by
   * internal name like [outputDir].
   */
  @get:OutputDirectory
  public abstract val crossModuleChangedOutputDir: DirectoryProperty

  /**
   * Updates [crossModuleChangedOutputDir] by rewriting only the classes whose hash changed
   * ([reconcileMirror]). `false` (`-Photswan.incrementalMirror=false`) rebuilds it whole in a staging dir.
   * An input, so flipping it re-runs the task.
   */
  @get:Input
  @get:Optional
  public abstract val incrementalMirror: Property<Boolean>

  /**
   * Cross-build store of emitted-class fingerprints (default
   * `<projectDir>/build/hotswan-v2/emitted-fingerprint/<compilation>.txt`): for each emitted user-form
   * class, the SHA-256 of its bytes as last confirmed delivered, and the app session that confirmed
   * them.
   *
   * This task neither reads nor writes it; it only stamps its absolute path into the mirror's
   * `.emitted-fingerprint.pending` sidecar header. The record is a claim about a live app process, so
   * only `HotReloadTask`, which probes that process, may act on it or advance it (see
   * [emitCrossModuleMirror]). It is a task property so the location is defined in one place.
   *
   * `@Internal` for the same reasons as [shapeFingerprintFile], and outside [outputDir] so it survives.
   * Missing, corrupt or first build means "all changed": deliver, never silently drop an edit.
   */
  @get:Internal
  public abstract val emittedFingerprintFile: org.gradle.api.file.RegularFileProperty

  /**
   * Cross-build cache of merged class bytes from `mergeSiblingWithOriginal`, the multi-pass ASM lift
   * that dominates the extract cost. Keyed by SHA-256 of the renamed sibling bytes plus SHA-256 of the
   * original user class bytes; the merge is a pure function of those, so an unchanged class reuses its
   * previous merged bytes. [outputDir] is still brought to the full set every run, so every consumer of
   * the output sees the same membership and bytes; memoization only changes the CPU cost. That is why
   * this is safe where per-input `@Incremental` processing is not.
   *
   * `@Internal`: side-state that must survive between builds, under
   * `build/hotswan-v2/merge-cache/<comp>/` outside [outputDir]. A miss, a corrupt entry or a first build
   * recomputes, which is byte-equal to a hit.
   */
  @get:Internal
  public abstract val mergeCacheDir: org.gradle.api.file.DirectoryProperty

  /**
   * Brings [dir] to exactly [wanted], writing only what differs.
   *
   * The end state is byte-for-byte what delete-and-rewrite would produce (same membership, same bytes);
   * only the cost differs.
   *
   * Deleting files that are no longer wanted is essential: a class that left the set and merely was not
   * rewritten would linger, and a stale `.class` in the push baseline is a silently stale reload. Files
   * are deleted first, then the directories they emptied.
   */
  internal fun materialiseExactly(dir: java.io.File, wanted: Map<String, ByteArray>) {
    dir.mkdirs()
    val keep = HashSet<String>(wanted.keys)
    dir.walkTopDown().filter { it.isFile }.toList().forEach { existing ->
      val rel = existing.relativeTo(dir).path
      if (rel !in keep) {
        existing.delete()
        return@forEach
      }
      val bytes = wanted.getValue(rel)
      // `length()` first: a size mismatch is decisive and costs no read.
      if (existing.length() != bytes.size.toLong() || !existing.readBytes().contentEquals(bytes)) {
        existing.writeBytes(bytes)
      }
      keep.remove(rel)
    }
    keep.forEach { rel ->
      val target = java.io.File(dir, rel)
      target.parentFile?.mkdirs()
      target.writeBytes(wanted.getValue(rel))
    }
    // Directories the deletions emptied. Deepest first, and only ones that are actually empty.
    dir.walkBottomUp().filter { it.isDirectory && it != dir }.forEach { d ->
      if (d.list()?.isEmpty() == true) d.delete()
    }
  }

  @TaskAction
  internal fun extract() {
    val outDir = outputDir.get().asFile
    outDir.mkdirs()
    val suffix = interpClassSuffix.get()
    // The merge cache lives outside [outputDir]. A content-addressed cache grows with every changed
    // class, so it is cleared wholesale past a generous cap; every entry is recomputed on a miss.
    val mergeCacheRoot = mergeCacheDir.get().asFile.also { it.mkdirs() }
    runCatching {
      val files = mergeCacheRoot.listFiles()
      if (files != null && files.size > MERGE_CACHE_MAX_ENTRIES) files.forEach { it.delete() }
    }

    // First pass: index every `.class` by the internal name in its constant pool (not the file name).
    // The full set is needed up front for the genuine-sibling guard below.
    //
    // Per-stage clock, reported at `quiet` at the end of the action.
    val stageClock = LongArray(8)
    var stageMark = System.nanoTime()
    fun mark(i: Int) {
      val now = System.nanoTime()
      stageClock[i] += now - stageMark
      stageMark = now
    }

    val byInternalName = HashMap<String, ByteArray>()
    sourceClassDirs.asFileTree.files.forEach { f ->
      if (!f.isFile || !f.name.endsWith(".class")) return@forEach
      val bytes = f.readBytes()
      val internalName = ClassFileAsmUtils.readInternalName(bytes)
      byInternalName[internalName] = bytes
    }
    mark(0) // read the compile output

    // Internal-name keyed, so a class appearing in several source dirs is deduplicated deterministically.
    val collected = mutableListOf<Pair<String, ByteArray>>()
    // File facades (`<pkg>/<File>Kt`) for which an `_INTERP` sibling exists. Their
    // hoisted `ComposableSingletons$<File>Kt` (+ nested `$lambda$N$1`) classes must
    // ride along verbatim (see the ComposableSingletons block below).
    val siblingedFacades = HashSet<String>()
    // Original shape (before `_INTERP` normalization) of every top-level instrumented user class, read
    // from the original class bytes, not the normalized sibling, for the cross-build shape check below.
    val currentShapes = HashMap<String, ShapeFingerprint.Shape>()
    for ((internalName, originalBytes) in byInternalName) {
      // An `_INTERP`-derived class is `Foo_INTERP` itself or a class generated inside its deep-copied
      // body (an anonymous `@Composable` lambda `Foo_INTERP$Bar$1`, etc.). `userEquivalentOfInterpClass`
      // returns the user-equivalent name (`Foo` / `Foo$Bar$1`) or `null`.
      val userInternalName = ClassFileAsmUtils.userEquivalentOfInterpClass(internalName, suffix) ?: continue
      // The `_INTERP` marker sits at one `$`-or-end boundary: `interpPrefix` is the name up to and
      // including it (`Foo_INTERP`), `userPrefix` the same without the marker (`Foo`).
      val splitAt = internalName.commonPrefixWith(userInternalName).length
      val interpPrefix = internalName.substring(0, splitAt + suffix.length)
      val userPrefix = interpPrefix.removeSuffix(suffix)
      // Genuine-sibling guard: a sibling is only emitted for a class that exists, so the outermost user
      // class must be in the same compile output. Otherwise this is the user's own class that happens to
      // carry the suffix, and stripping it would register it under the wrong name.
      val userOuter = userInternalName.substringBefore('$')
      if (userOuter !in byInternalName) {
        logger.warn(
          "[HotSwan v2] BytecodeExtractor: skipping '$internalName' — it carries " +
            "'$suffix' but no '$userOuter' class exists in the compile output, " +
            "so it's a user-declared class, not an sibling.",
        )
        continue
      }
      // A file-facade sibling (`<pkg>/<File>Kt_INTERP`, user form `<pkg>/<File>Kt`) means its
      // `ComposableSingletons$<File>Kt` rides along below.
      if (internalName == interpPrefix && '$' !in userPrefix && userPrefix.endsWith("Kt")) {
        siblingedFacades.add(userPrefix)
      }
      // Rename every constant-pool reference from `Foo_INTERP` to `Foo`, and from a nested
      // `Foo_INTERP$Bar$1` to `Foo$_INTERP$Bar$1`. The runtime `ClassTable` keys on the user class name
      // (dispatch calls `Interpreter.dispatch("com/.../Foo", ...)`), so the pushed bytes must carry it. A
      // nested class does not take `Foo$Bar$1` because the original `Foo` may compile a different class
      // under that name (see [ClassFileAsmUtils.renameClass]).
      val renamedBytes0 = ClassFileAsmUtils.renameClass(
        bytes = originalBytes,
        oldInternalName = interpPrefix,
        newInternalName = userPrefix,
      )
      // Merge what the sibling lacks from the original class. `ClassSplitter` copies method bodies into
      // the sibling, but not `<clinit>`, static fields and their accessors, constructors, the synthetic
      // `access$X` / `X$default` forwarders, or the interface list. The sibling-derived `Foo` is the
      // interpreter's baseline, so a body reaching any of these would miss in the ClassTable, fall
      // through to ART and fail with `NoSuchMethodError` (or `ClassCastException` for an interface)
      // whenever the on-device DEX predates the member. Only the top-level sibling (`Foo_INTERP` ->
      // `Foo`) is merged; nested lambda siblings hold no such state.
      val renamedBytes = if (internalName == interpPrefix) {
        byInternalName[userInternalName]?.let { originalUserBytes ->
          // Record the original shape from the un-rewritten bytes (the sibling's super is forced to
          // `Object` and its interfaces are stripped). Nested lambda siblings are not tracked; a
          // renumbered nested lambda can change its supertypes, which the runtime recomputes.
          val originalInterfaces = ClassFileAsmUtils.readInterfaces(originalUserBytes)
          currentShapes[userInternalName] = ShapeFingerprint.Shape(
            superName = ClassFileAsmUtils.readSuperName(originalUserBytes) ?: "java/lang/Object",
            interfaces = originalInterfaces,
            objectMethods = ClassFileAsmUtils.readObjectMethodStatics(originalUserBytes),
          )
          // Merge order (see [ClassFileAsmUtils.mergeSiblingWithOriginal]):
          //  1. `<clinit>`, static fields and their accessors, first, so later field checks see them;
          //  2. user constructors and their backing instance fields;
          //  3. instance fields of a new subclass whose constructor is not lifted (a super-init other
          //     than `Object.<init>()V` would fail verification on the Object-super shell), so the
          //     accessor lift still finds them;
          //  4. `access$X` / `X$default` forwarders, which skip an accessor touching a field the sibling
          //     lacks, hence after 1 to 3;
          //  5. the original interface list, re-stamped last so it survives every pass. Interfaces are
          //     pure type markers; the superclass stays `Object`.
          // An `object`-shaped original skips 2 and 3, so its real `<init>` (with any `init {}` side
          // effects) never re-runs interpreted; edits to an object's `init {}` do not hot-reload.
          // Memoized by (renamed sibling, original class) hash; the merge only runs on a miss.
          memoizedMerge(mergeCacheRoot, renamedBytes0, originalUserBytes) {
            ClassFileAsmUtils.mergeSiblingWithOriginal(
              siblingBytes = renamedBytes0,
              originalClassBytes = originalUserBytes,
              originalInterfaces = originalInterfaces,
            )
          }
        } ?: renamedBytes0
      } else {
        renamedBytes0
      }
      // Keyed by the name the renamed bytes declare: `Foo` for the sibling, `Foo$_INTERP$...` for a nested class.
      collected += ClassFileAsmUtils.readInternalName(renamedBytes) to renamedBytes
    }

    // `ComposableSingletons$<File>Kt` ride-along. Compose hoists a file's zero-capture composable lambdas
    // into `ComposableSingletons$<File>Kt` (`getLambda$N$impl()` accessors plus `$lambda$N$1` holder
    // classes), which has no `_INTERP` form and stays in the DEX. A structural edit that adds a hoisted
    // lambda makes the sibling body call a new `getLambda$...$impl()` that the pre-edit DEX lacks
    // (`NoSuchMethodError` on first paint), so these classes ship verbatim. The runtime registers them
    // interpreter-resident; native code referencing older accessors keeps resolving the DEX copy.
    //
    // Every `ComposableSingletons$<File>Kt` ships, not only those whose facade has a sibling:
    // [HotswanClassTransformTask] rewrites the hoisted-lambda bodies on all of them, and a rewritten stub
    // whose class was not shipped fails at runtime with `IllegalStateException: class ... not registered`
    // (for example, a composable lambda inside a file with no top-level composable). The extra classes
    // are small and only add registration work.
    mark(1) // merge / sibling passes

    for ((internalName, bytes) in byInternalName) {
      // `<pkg>/ComposableSingletons$<File>Kt` and its nested `$lambda$N$1` (etc.) classes.
      val csIdx = internalName.lastIndexOf("ComposableSingletons$")
      if (csIdx < 0) continue
      // Skip anything already collected above.
      if (collected.any { it.first == internalName }) continue
      collected += internalName to bytes
    }

    // Verbatim user-package classes, written to a separate dir: classes in a package of this module's
    // siblinged code that have no `_INTERP` form (a new `object`, `enum class`, `sealed class`, ...).
    // Without them, an edit referencing a new declaration hits `ClassNotFoundException` on ART, whose
    // DEX predates it. [PackageInterpAssetsTask] ships only digests for [extraUserClassesOutputDir],
    // [HotReloadTask] pushes both dirs, and the runtime's ART probe ([ClassTable.setArtClassProbe])
    // skips classes ART already has.
    mark(2) // second pass over every class

    val collectedNames = collected.map { it.first }.toHashSet()
    val userPackages = LinkedHashSet<String>()
    // Siblinged facades give file-level packages (`<pkg>/<File>Kt`).
    for (facade in siblingedFacades) {
      val pkg = facade.substringBeforeLast('/', missingDelimiterValue = "")
      userPackages.add(pkg)
    }
    // Siblinged user classes add packages too (a module with only classes and no top-level functions).
    // `collectedNames` already holds the user names (`Foo`) since the rename happened above.
    for (name in collectedNames) {
      val pkg = name.substringBeforeLast('/', missingDelimiterValue = "")
      userPackages.add(pkg)
    }
    val extraCollected = mutableListOf<Pair<String, ByteArray>>()
    val compiledFallbacks = ClassFileAsmUtils.compiledFallbackClasses(byInternalName)
    for ((internalName, bytes) in byInternalName) {
      if (internalName in collectedNames) continue
      // Any class carrying `_INTERP` (top-level or nested) was handled, or skipped as the user's own
      // class, by the main loop.
      if (ClassFileAsmUtils.userEquivalentOfInterpClass(internalName, suffix) != null) continue
      // `ComposableSingletons$<File>Kt` and its holders were handled above.
      if (internalName.contains("ComposableSingletons$")) continue
      // Reached only from a rewritten method's compiled twin: never loaded on a device, never pushed.
      if (internalName in compiledFallbacks) continue
      val pkg = internalName.substringBeforeLast('/', missingDelimiterValue = "")
      if (pkg !in userPackages) continue
      extraCollected += internalName to bytes
    }
    mark(3) // extra collection

    val extraDir = extraUserClassesOutputDir.get().asFile
    extraDir.deleteRecursively()
    extraDir.mkdirs()
    extraCollected.sortedBy { it.first }.forEach { (internalName, bytes) ->
      val target = extraDir.resolve("$internalName.class")
      target.parentFile.mkdirs()
      target.writeBytes(bytes)
    }
    if (extraCollected.isNotEmpty()) {
      logger.info(
        "[HotSwan v2] BytecodeExtractor: shipped ${extraCollected.size} verbatim user-package " +
          "class(es) to ${extraDir.absolutePath} for hot-reload (subset of these may " +
          "be skipped at register time by the runtime's ART-presence probe).",
      )
    }

    // Sorted by internal name: the `buildId` SHA-256 input order must be reproducible across rebuilds.
    val sorted = collected.sortedBy { it.first }
    val buildId = computeBuildId(sorted)
    // Everything this directory should contain, gathered before anything is written so it can be
    // reconciled in one pass ([materialiseExactly]). Keys are the user class internal names, matching
    // what `ClassTable.installOrSwapFromBytecode` registers the bytes under at runtime.
    //
    // `restart-required.txt` is deliberately absent: `detectIncompatibleShapeChange` writes it after
    // this call when needed, and leaving it out of this map is what clears a stale one.
    val wanted = LinkedHashMap<String, ByteArray>(sorted.size + 1)
    sorted.forEach { (internalName, bytes) -> wanted["$internalName.class"] = bytes }
    wanted["manifest.txt"] = (
      buildString {
        appendLine("# HotSwan v2 interpreter-side class manifest")
        appendLine("version: ${versionName.get()}")
        appendLine("buildId: $buildId")
        appendLine("count: ${sorted.size}")
        // User class FQNs (dot-separated), matching the push payload and `InterpreterReloadRequest`.
        sorted.forEach { (internalName, _) ->
          appendLine(internalName.replace('/', '.'))
        }
      }
      ).toByteArray(Charsets.UTF_8)
    materialiseExactly(outDir, wanted)
    mark(5) // outDir reconcile

    emitCrossModuleMirror(sorted, extraCollected.sortedBy { it.first })
    mark(6) // cross-module mirror (see [reconcileMirror])

    detectIncompatibleShapeChange(currentShapes, outDir)
    val refusedKey = refusedModuleKey.orNull
    val refusedDir = refusedManifestDir.orNull?.asFile
    if (refusedKey != null && refusedDir != null) {
      val gathered = outDir.resolve(RefusedDeclarations.FILE_NAME)
      RefusedDeclarations.gather(refusedDir, refusedKey, RefusedDeclarations.dottedNames(byInternalName.keys), gathered)
      // The application's reload reads another module through its cross-module mirror, not this directory, and a
      // refused declaration in a library (a generic composable in a design-system module) must be compared too.
      crossModuleChangedOutputDir.orNull?.asFile?.takeIf { it.isDirectory }?.let { mirror ->
        gathered.copyTo(mirror.resolve(RefusedDeclarations.FILE_NAME), overwrite = true)
      }
    }
    mark(4) // materialise the output
    // `quiet`, not `info`: the IDE runs Gradle with `-q` and no caller of a hot reload passes `-i`, so
    // `quiet` is the only level every caller sees. Purely diagnostic: no `hotReload:` head (no outcome
    // parser keys on it) and no `failed`/`error`/`skipped`/`partial` token, so the IDE leaves it uncoloured.
    logger.quiet(
      "hotswan-extract: read={}ms merge={}ms extraDirs={}ms outDir={}ms mirror={}ms tail={}ms classes={}",
      stageClock[0] / 1_000_000,
      stageClock[1] / 1_000_000,
      stageClock[3] / 1_000_000,
      stageClock[5] / 1_000_000,
      stageClock[6] / 1_000_000,
      stageClock[4] / 1_000_000,
      byInternalName.size,
    )
  }

  /**
   * Writes the cross-module mirror.
   *
   * [sorted] is every emitted user-form class ([outputDir]'s contents). All of them, plus the verbatim
   * extras, go into [crossModuleChangedOutputDir] with a pending sidecar holding this build's full
   * fingerprint and the absolute path of the committed store it promotes into.
   *
   * The mirror is deliberately not diffed against [emittedFingerprintFile] here. The committed record
   * means "app process X holds these bytes", and it outlives that process: after a force-stop,
   * reinstall or crash the new process starts from the install-time DEX. Only the push can check that
   * the record still describes the running app (`HotReloadTask.recordDescribesRunningApp` probes its
   * session id); this task never talks to a device. A class filtered out here could not be put back by
   * the push, so after an app restart an edit would be silently missing behind a successful reload.
   * Instead, `HotReloadTask`'s session-gated `staleDeliveredClassFilesIn` drops what the device already
   * holds: the same selectivity on an ordinary push, and everything on the first push after a restart,
   * exactly like the app's own classes (`staleDeliveredAppOwnWithSurvivorBytes`).
   *
   * Both [outputDir]'s set and [extraUserClassesOutputDir]'s verbatim classes are mirrored. The latter is
   * required: a facade with only top-level `val`s (`val ProbeBg = Color(...)`) has no `_INTERP` sibling,
   * so its `<File>Kt` lands among the extras, and mirroring only the siblings would never deliver it.
   *
   * Any IO failure is logged and swallowed: the app does not get this module's cross-module classes this
   * run, and the build never breaks.
   */
  private fun emitCrossModuleMirror(
    sorted: List<Pair<String, ByteArray>>,
    extraSorted: List<Pair<String, ByteArray>>,
  ) {
    val xDir = crossModuleChangedOutputDir.get().asFile
    val fpFile = emittedFingerprintFile.orNull?.asFile ?: run {
      logger.info(
        "[HotSwan v2] cross-module delivery: no emittedFingerprintFile wired — cross-module " +
          "delivery disabled for this compilation.",
      )
      // Still leave a valid (empty) mirror so the app never aggregates a stale set from an earlier build.
      atomicReplaceDir(xDir) { /* nothing */ }
      return
    }
    try {
      // Fingerprint the union of the renamed sibling set ([outputDir]) and the verbatim set
      // ([extraUserClassesOutputDir]). The verbatim pass excludes anything already collected, but if a
      // name ever appeared in both, `putIfAbsent` keeps the merged sibling.
      val union = LinkedHashMap<String, ByteArray>(sorted.size + extraSorted.size)
      for ((name, bytes) in sorted) union[name] = bytes
      for ((name, bytes) in extraSorted) union.putIfAbsent(name, bytes)
      val current = LinkedHashMap<String, String>(union.size)
      for ((name, bytes) in union) current[name] = EmittedClassFingerprint.hash(bytes)
      // This build's full fingerprint as a pending sidecar inside the mirror (not a `.class`, so the push
      // walker ignores it). Its header carries the committed store's absolute path, which is how
      // `HotReloadTask` both promotes it after a confirmed push and finds the store its session-gated
      // already-delivered filter thins against. The committed [fpFile] is never written here.
      val sidecar = EmittedClassFingerprint.serializePending(fpFile.absolutePath, current)
      if (incrementalMirror.getOrElse(true)) {
        reconcileMirror(xDir, union, current, sidecar)
      } else {
        // Whole rewrite in a staging dir (`incrementalMirror = false`).
        atomicReplaceDir(xDir) { stage ->
          for ((name, bytes) in union) {
            val target = stage.resolve("$name.class")
            target.parentFile.mkdirs()
            target.writeBytes(bytes)
          }
          stage.resolve(EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(sidecar)
        }
      }
      logger.info(
        "[HotSwan v2] cross-module delivery: mirrored ${union.size} emitted class(es) to " +
          "${xDir.absolutePath} — the app's hotReload drops the ones its RUNNING " +
          "process already holds (committed fingerprint + app-session proof) and " +
          "advances that fingerprint only after the app confirms delivery.",
      )
    } catch (e: Exception) {
      logger.warn(
        "[HotSwan v2] cross-module mirror skipped " +
          "(${e.javaClass.simpleName}: ${e.message}) — hot reload proceeds " +
          "without this module's cross-module facades this run (fail-safe).",
      )
    }
  }

  /**
   * Brings the cross-module mirror to exactly [classes] plus [sidecarText], writing only what changed.
   *
   * The mirror stays the full candidate set every build ([emitCrossModuleMirror] explains why); only the
   * cost changes. The previous pending sidecar names every file and its hash, so it says what is on disk
   * without reading it: a class whose hash matches is left alone, a changed or new one is written, and
   * one that left the set is deleted.
   *
   * That holds only while the sidecar describes the files, so it is deleted before the first file is
   * touched and written after the last. An interrupted run leaves no sidecar, and the next run falls back
   * to [materialiseExactly], which compares bytes and repairs a half-done state. Nothing else writes this
   * directory and its only reader is the same build's later `hotReload<V>`, so no staging swap is needed.
   */
  internal fun reconcileMirror(
    dir: java.io.File,
    classes: Map<String, ByteArray>,
    hashes: Map<String, String>,
    sidecarText: String,
  ) {
    dir.mkdirs()
    val sidecar = java.io.File(dir, EmittedClassFingerprint.PENDING_SIDECAR_NAME)
    val previous = sidecar.takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.let { EmittedClassFingerprint.committedBodyOf(it) }
      ?.let { EmittedClassFingerprint.parse(it) }
    sidecar.delete()
    if (previous == null) {
      materialiseExactly(dir, classes.entries.associate { (name, bytes) -> "$name.class" to bytes })
    } else {
      for (name in previous.keys) {
        if (name in classes) continue
        var gone: java.io.File? = java.io.File(dir, "$name.class").takeIf { it.delete() }?.parentFile
        while (gone != null && gone != dir && gone.list()?.isEmpty() == true && gone.delete()) gone = gone.parentFile
      }
      for ((name, bytes) in classes) {
        val target = java.io.File(dir, "$name.class")
        // `length()` costs no read and catches a file that is gone (0) under a hash that still matches.
        if (previous[name] == hashes[name] && target.length() == bytes.size.toLong()) continue
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
      }
    }
    sidecar.writeText(sidecarText)
  }

  /**
   * Near-atomic directory replace. Populates a fresh staging dir (a sibling, so the rename stays on one
   * volume) via [populate], deletes [dir], then renames the staging dir into place, so a reader never
   * sees a partially populated tree.
   *
   * Two windows are not atomic: between the delete and the rename [dir] is absent (read as an empty
   * mirror, so the module contributes nothing this push), and the cross-filesystem fallback copies
   * recursively. Both are acceptable because the only reader is the same build's later `hotReload<V>`,
   * which Gradle orders after this task. `File.renameTo` is best effort; when it fails the contents are
   * copied instead so the build proceeds. The staging dir is always cleaned up.
   */
  private inline fun atomicReplaceDir(dir: java.io.File, populate: (java.io.File) -> Unit) {
    dir.parentFile?.mkdirs()
    val stage = java.io.File(
      dir.parentFile,
      "${dir.name}.staging-${ProcessHandle.current().pid()}-${System.nanoTime()}",
    )
    stage.deleteRecursively()
    stage.mkdirs()
    try {
      populate(stage)
      dir.deleteRecursively()
      if (!stage.renameTo(dir)) {
        // Cross-device or racing rename: fall back to a copy.
        dir.mkdirs()
        stage.walkTopDown().forEach { src ->
          if (src == stage) return@forEach
          val rel = stage.toPath().relativize(src.toPath()).toString()
          val dst = java.io.File(dir, rel)
          if (src.isDirectory) {
            dst.mkdirs()
          } else {
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = true)
          }
        }
      }
    } finally {
      stage.deleteRecursively()
    }
  }

  /**
   * Cross-build incompatible class change detection.
   *
   * Compares this build's original instrumented-class shapes ([currentShapes], captured before `_INTERP`
   * normalization) with the previous build's in [shapeFingerprintFile]. A class present in both builds
   * whose superclass changed or whose interfaces were added or removed cannot be swapped in process, so
   * this writes a `restart-required.txt` marker into [outDir] (the push only takes `.class` files).
   * [HotReloadTask] reads the marker and fails the push with the existing `RESTART_REQUIRED`
   * GradleException, the text channel the IDE plugin already parses.
   *
   * Then overwrites the store with this build's shapes. IO failures are logged and swallowed: broken
   * side-state means "hot reload as usual", never a false restart or a failed build.
   */
  private fun detectIncompatibleShapeChange(
    currentShapes: Map<String, ShapeFingerprint.Shape>,
    outDir: java.io.File,
  ) {
    // [outDir] was reconciled to this build's set (which never includes the marker) before this runs,
    // so a marker exists only if this run writes it below.
    val markerFile = outDir.resolve("restart-required.txt")
    val fpFile = shapeFingerprintFile.orNull?.asFile ?: run {
      logger.info("[HotSwan v2] shape check: no shapeFingerprintFile wired — shape-change detection disabled.")
      return
    }
    try {
      val prior = ShapeFingerprint.parse(fpFile.takeIf { it.isFile }?.readText())
      val findings = ShapeFingerprint.diff(prior, currentShapes)
      if (findings.isNotEmpty()) {
        markerFile.writeText(ShapeFingerprint.renderMarker(findings))
        findings.forEach {
          logger.warn(
            "[HotSwan v2] shape check: incompatible class change — ${it.reason}. " +
              "The hot-reload push will signal RESTART_REQUIRED (a true process " +
              "restart is required for this edit; an in-process swap would corrupt " +
              "vtable/field layout or CCE).",
          )
        }
      }
      // Persist this build's shapes for the next build's comparison.
      fpFile.parentFile?.mkdirs()
      fpFile.writeText(ShapeFingerprint.serialize(currentShapes))
    } catch (e: Exception) {
      logger.warn(
        "[HotSwan v2] shape check: shape-change detection skipped (${e.javaClass.simpleName}: " +
          "${e.message}) — hot reload proceeds normally (fail-safe: never a false restart).",
      )
    }
  }

  private fun computeBuildId(sorted: List<Pair<String, ByteArray>>): String {
    val md = MessageDigest.getInstance("SHA-256")
    sorted.forEach { (_, bytes) -> md.update(bytes) }
    return md.digest().joinToString("") { "%02x".format(it) }
  }
}

/**
 * Bump whenever `mergeSiblingWithOriginal` can produce different bytes for the same input pair. The
 * cache key covers only the input hashes and nothing else invalidates the cache, so without a bump a
 * class whose sibling bytes did not change would keep its stale merged bytes after an upgrade.
 */
private const val MERGE_CACHE_VERSION = 3
private const val MERGE_CACHE_MAX_ENTRIES = 4000

/**
 * Returns the memoized merged bytes for [renamedSiblingBytes] + [originalUserBytes], computing and
 * caching them on a miss. The merge is deterministic, so a hit is byte-equal to a fresh compute. Any
 * cache read or write failure falls back to [compute]. Top-level so it is unit-testable without a
 * Gradle fixture.
 */
internal fun memoizedMerge(
  cacheDir: java.io.File,
  renamedSiblingBytes: ByteArray,
  originalUserBytes: ByteArray,
  compute: () -> ByteArray,
): ByteArray {
  val key = "${EmittedClassFingerprint.hash(renamedSiblingBytes)}_" +
    "${EmittedClassFingerprint.hash(originalUserBytes)}_v$MERGE_CACHE_VERSION"
  val cacheFile = java.io.File(cacheDir, "$key.bin")
  // Accept a hit only if it is a complete `.class` (0xCAFEBABE magic), so a truncated or corrupt entry
  // is never returned.
  runCatching { if (cacheFile.isFile) cacheFile.readBytes() else null }.getOrNull()?.let { cached ->
    if (cached.size >= 4 && cached[0] == 0xCA.toByte() && cached[1] == 0xFE.toByte() &&
      cached[2] == 0xBA.toByte() && cached[3] == 0xBE.toByte()
    ) {
      return cached
    }
  }
  val merged = compute()
  // Atomic write (temp + rename) so a concurrent reader never observes a half-written entry.
  runCatching {
    val tmp = java.io.File(cacheDir, "$key.bin.tmp-${System.nanoTime()}")
    tmp.writeBytes(merged)
    if (!tmp.renameTo(cacheFile)) tmp.delete()
  }
  return merged
}
