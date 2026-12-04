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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import java.io.File

/**
 * IR entry point of the interpreter compiler plugin. After the Compose sentinel
 * ([runComposeIrSentinel]) it runs, each pass behind its own flag: the reloadable adapter,
 * group-key stabilization, the adapter subject manifest, exit thunks, the registry prologue,
 * literal and resource wrapping, the dispatch
 * rewrite with `_INTERP` siblings, and, for a reload delta, file-local promotion and the install
 * entry.
 */
public class InterpreterIrGenerationExtension(
  private val dispatchRewriteEnabled: Boolean = false,
  private val excludePatterns: List<String> = emptyList(),
  private val literalPatchingEnabled: Boolean = false,
  /**
   * kotlinc's class output directory (`JVMConfigurationKeys.OUTPUT_DIRECTORY`), used to anchor
   * `skipped-patterns.json` and other sidecars under the module's `build/` dir (see
   * [SkipLogWriter.outputFileFor]). `null` means no JSON is written (the per-skip `INFO` lines still
   * do).
   */
  private val outputDirectory: File? = null,
  /**
   * Admit top-level Kotlin `object` declarations into the `_INTERP` sibling instrumentation.
   * Default `false`. See [ClassSplitter]'s matching constructor parameter.
   */
  private val instrumentObjects: Boolean = false,
  /**
   * When `true`, [RegistryPrologueInjector] prepends a `HotSwanRegistry.consult(...)` funKey
   * prologue to every opted-in `@Composable` body, so an installed override diverts it on
   * recomposition. Default `false` (the injector never runs). Threaded from the Gradle plugin's
   * `injectM0Prologue` property as `-P plugin:...:injectM0Prologue=true`.
   */
  private val injectM0Prologue: Boolean = false,
  /**
   * When `true`, [ReloadableAdapterInjector] rewrites every opted-in (`@Reloadable`) `@Composable`
   * into the registry-driven reloadable shape (`HotSwanBlocks.blockFor` plus a
   * `rememberComposableLambda` adapter), so an installed op-stream reloads the body with state
   * preserved. Default `false` (the injector never runs). Threaded from the Gradle plugin's
   * `injectReloadAdapter` property. For a given function the adapter replaces the registry
   * prologue; the two are mutually exclusive.
   */
  private val injectReloadAdapter: Boolean = false,
  /**
   * Blanket targeting. When `true`, the adapter pass runs (as with [injectReloadAdapter]) without
   * requiring `@Reloadable`: every eligible `@Composable` is rewritten, except composables that
   * already carry a hand-written adapter or are `@ComposableThunk` exit targets. Default `false`.
   * Threaded from the Gradle plugin's `reloadAdapterBlanket` property.
   */
  private val reloadAdapterBlanket: Boolean = false,
  /**
   * The reload delta's declaration set (`"<fqName>(<paramTypeFqNames>)"` subject keys) whose bodies
   * [DeltaInstallEntryInjector] installs from the delta entry. Empty, the default, means no delta.
   */
  private val deltaInstallDecls: List<String> = emptyList(),
  /**
   * The declarations the running app does not have; see
   * [InterpreterCommandLineProcessor.OPTION_DELTA_ABSENT_DECLS]. A delta references the promoted
   * file-locals its copied bodies name and assumes the device's image exports them; one added by
   * this edit cannot be there, and the image would fail to `dlopen` with "symbol not found in flat
   * namespace". Empty on every build that is not a delta.
   */
  private val deltaAbsentDecls: List<String> = emptyList(),
  /**
   * When `true`, [DeltaFileLocalPromotion] makes the top-level `private` declarations referenced by
   * adapted bodies `internal` under mangled names, so a delta can link them. Set only for iOS
   * simulator dynamic-cache builds, where the device image and every delta are built with the same
   * settings.
   */
  private val promoteFileLocalRefs: Boolean = false,
  /** Whether a delta entry drops the overlay keys of what it installs (false: kill switch). */
  private val deltaLiteralOverlayDrop: Boolean = true,
  /** Whether the adapter keys each memoized lambda by its captures (false: kill switch). */
  private val memoEveryCapture: Boolean = true,
  /**
   * Replaces the module's `build/` for every sidecar this extension writes; `null` keeps the normal
   * anchors. Set only by the resident one-file compile.
   */
  private val sidecarBuildDir: File? = null,
  /**
   * The installed build's [LiteralFrozenTable], for a resident unit: a property it names with a
   * reader outside the unit stays frozen. `null` for every module compile.
   */
  private val literalFrozenFrom: File? = null,
  /** The compile task's name: its keys and frozen table also go under `literal-keys/<scope>/`. */
  private val literalKeysScope: String? = null,
  /** Keep compiled bodies behind the dispatch stubs ([ClassSplitter.keepCompiledBodiesBehindStubs]). */
  private val keepCompiledBodies: Boolean = true,
  /** The compile's diagnostics, from the registrar's configuration. */
  private val messageCollector: MessageCollector,
) : IrGenerationExtension {

  /**
   * Test-only seam: when non-null, every skip the fail-safe guard records is also appended here, so
   * an in-process compiler test can assert on the records without parsing `skipped-patterns.json`.
   * Set through the `internal` secondary constructor so the public constructor is unchanged.
   */
  internal var skipRecordSink: MutableList<SkipRecord>? = null
    private set

  internal constructor(
    dispatchRewriteEnabled: Boolean,
    excludePatterns: List<String>,
    literalPatchingEnabled: Boolean,
    skipRecordSink: MutableList<SkipRecord>?,
    outputDirectory: File? = null,
    instrumentObjects: Boolean = false,
    sidecarBuildDir: File? = null,
    literalKeysScope: String? = null,
    keepCompiledBodies: Boolean = true,
    messageCollector: MessageCollector,
  ) : this(
    dispatchRewriteEnabled,
    excludePatterns,
    literalPatchingEnabled,
    outputDirectory,
    instrumentObjects,
    sidecarBuildDir = sidecarBuildDir,
    literalKeysScope = literalKeysScope,
    keepCompiledBodies = keepCompiledBodies,
    messageCollector = messageCollector,
  ) {
    this.skipRecordSink = skipRecordSink
  }
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    // Fail if the Compose compiler did not run first (catches plugin orders that bypass the Gradle
    // guard), before any pass touches the module.
    runComposeIrSentinel(moduleFragment)
    // The adapter runs before the registry prologue so it can claim its composables. Both run on
    // Kotlin/Native and no-op without their runtime symbols. The adapter runs under
    // `injectReloadAdapter` (marker mode) or `reloadAdapterBlanket`.
    val m1Enabled = injectReloadAdapter || reloadAdapterBlanket
    // The adapter's extracted baselines, kept for the delta pass at the end of this method. Empty
    // on every build without the adapter.
    var adaptedBaselines: List<AdaptedBaseline> = emptyList()
    // ...and its declines, so a delta refusal can quote the adapter's own reason.
    var adapterDeclines: List<AdapterExclusionRecord> = emptyList()
    // ...and, for value composables it adapted but could not lift a delta baseline out of, why.
    // That is not a decline (the composable is adapted and socket-reloadable), so it is carried
    // separately and lets the delta refusal name the reference.
    var valueBaselineRefusals: Map<String, String> = emptyMap()
    var memoKeyDeclines: List<ReloadableAdapterInjector.MemoKeyDecline> = emptyList()
    val m1Adapted: Set<IrSimpleFunction> =
      if (m1Enabled) {
        // The one-shot memo re-init arm uses the `promoteFileLocalRefs` flag rather than its own:
        // both exist only for reload deltas and must be identical between the app build and the
        // delta build of the same source.
        val injector = ReloadableAdapterInjector(
          pluginContext,
          messageCollector = messageCollector,
          blanket = reloadAdapterBlanket,
          sidecarBuildDir = sidecarBuildDir,
          memoReinitArm = promoteFileLocalRefs,
          memoEveryCapture = memoEveryCapture,
        )
        val adapted = injector.inject(moduleFragment)
        adaptedBaselines = injector.adaptedBaselines
        adapterDeclines = injector.exclusions.toList()
        valueBaselineRefusals = injector.valueBaselineRefusals.toMap()
        memoKeyDeclines = injector.memoKeyDeclineSites.toList()
        if (adapted.isNotEmpty()) {
          System.out.println(
            "[HotSwan v2] reloadable adapter generated for ${adapted.size} composable(s)" +
              if (reloadAdapterBlanket) " (blanket)" else "",
          )
        }
        adapted
      } else {
        emptySet()
      }
    // Group keys: after the adapter (which reports memo sites that keep Compose's key) and before
    // the exit registrar and delta passes, so later copies carry the rewritten keys. A no-op
    // without the producer's annotations.
    var callGroupWithdrawn: Set<IrSimpleFunction> = emptySet()
    if (pluginContext.referenceClass(GroupKeyStabilizer.ANNOTATION_CLASS_ID) != null) {
      val r = GroupKeyStabilizer().stabilize(moduleFragment, memoKeyDeclines)
      callGroupWithdrawn = r.callWithdrawn
      if (r.anchors > 0 || r.inline > 0 || r.value > 0 || (r.functions > 0 && r.inlineAnchors == 0)) {
        runCatching {
          messageCollector.report(
            CompilerMessageSeverity.INFO,
            "[HotSwan v2] group keys: ${r.rewritten}/${r.anchors} rewritten in ${r.functions} composable(s), " +
              "${r.unresolved.size} unresolved, ${r.withdrawn} withdrawn, ${r.withdrawnForMemo} withdrawn for memo" +
              (if (r.inline > 0) ", ${r.inline} inline skipped" else "") +
              (if (r.value > 0) ", ${r.value} value skipped" else "") +
              if (r.unresolved.isEmpty()) "" else " ${r.unresolved.take(8)}",
          )
        }
      }
      // Only a producer of another version writes unknown kinds, so say so loudly.
      if (r.unknownKinds.isNotEmpty()) {
        runCatching {
          messageCollector.report(
            CompilerMessageSeverity.WARNING,
            "[HotSwan v2] group-key anchors of a kind this compiler plugin does not know (${r.unknownKinds}): the HotSwan " +
              "compiler plugins on this compile are of different versions (a partial publish or an edited plugin " +
              "classpath), so a reload can read a composable's slots off. Resolve `interpreter-compiler` and " +
              "`interpreter-compiler-pre` at one version.",
          )
        }
      }
      // Its own line and denominator, since inline wrappers run without group keys.
      if (r.inlineAnchors > 0) {
        runCatching {
          messageCollector.report(
            CompilerMessageSeverity.INFO,
            "[HotSwan v2] inline content keys: ${r.inlineWrapped}/${r.inlineAnchors} wrapped " +
              "(${r.inlineRekeyed} crossinline re-keyed, ${r.inlineUnshared} unshared), " +
              "${r.inlineDeclined.size} left to the interpreted body alone" +
              if (r.inlineDeclined.isEmpty()) "" else " ${r.inlineDeclined.take(8)}",
          )
        }
      }
      // Its own line and denominator. INFO: nothing here is the user's to fix, and a withdrawn
      // function still reloads through the compiled path.
      if (r.callAnchors > 0) {
        runCatching {
          messageCollector.report(
            CompilerMessageSeverity.INFO,
            "[HotSwan v2] call groups: ${r.callWrapped}/${r.callAnchors} opened (${r.callUnshared} unshared), " +
              "${r.callDeclined.size} declined, ${r.callWithdrawn.size} composable(s) left to the compiled reload" +
              if (r.callDeclined.isEmpty()) "" else " ${r.callDeclined.take(8)}",
          )
        }
      }
      reportMemoDeclines(memoKeyDeclines, r.withdrawingDeclines, pluginContext)
    } else {
      reportMemoDeclines(memoKeyDeclines, emptySet(), pluginContext)
    }
    // The subject keys the adapter actually turned into `blockFor` sites, which the producer's
    // `covered` flag cannot know; the iOS fast-path gate intersects the two. Written even when
    // empty. Derived once, before [DeltaFileLocalPromotion] renames anything, for both the manifest
    // and the delta injector.
    val m1AdaptedSubjectKeys: List<String>? =
      runCatching { m1Adapted.mapNotNull { it.hotswanReloadableSubjectKey() } }.getOrNull()
    if (m1Enabled) {
      // A function whose call groups the compiled body lacks must not run an interpreted body over
      // this build: it is left out of the published subjects (which the delta gate reads too), so
      // its edits take the full relink. `m1AdaptedSubjectKeys` stays whole for the delta injector.
      val instantSubjects = m1Adapted - callGroupWithdrawn
      val instantKeys = if (callGroupWithdrawn.isEmpty()) {
        m1AdaptedSubjectKeys
      } else {
        runCatching { instantSubjects.mapNotNull { it.hotswanReloadableSubjectKey() } }.getOrNull()
      }
      writeAdapterSubjectsManifest(moduleFragment, instantSubjects, instantKeys, pluginContext)
    }
    // Real `@Composable` exits: fill `HotSwanComposableThunks.invokeComposable` so an interpreted
    // body can call compiled composables. Under `reloadAdapterBlanket` every eligible composable
    // also becomes an exit target (same funKey, separate registry).
    val m1ThunkClaimed: Set<IrSimpleFunction> =
      if (m1Enabled) {
        ComposableThunkInjector(
          pluginContext,
          messageCollector = messageCollector,
          outputDirectory = outputDirectory,
          blanket = reloadAdapterBlanket,
          sidecarBuildDir = sidecarBuildDir,
        )
          .inject(moduleFragment)
      } else {
        emptySet()
      }
    if (injectM0Prologue) {
      val injected =
        RegistryPrologueInjector(pluginContext).inject(moduleFragment, exclude = m1Adapted + m1ThunkClaimed)
      if (injected > 0) {
        System.out.println("[HotSwan v2] funKey prologue injected into $injected composable(s)")
      }
    }
    // Literal-wrap pass, gated by `literalPatchingEnabled`. Runs before the dispatch rewrite so the
    // `Interpreter.literalXxx(...)` wrappers land in the original bodies, which
    // `rewriteUserClassBodies` stashes for the `_INTERP` siblings, and in bodies left native. It
    // does not need `dispatchRewriteEnabled`: native code reads the patched value too.
    if (literalPatchingEnabled) {
      // A table the unit was told to read but cannot is a compile error, not an empty set: the unit
      // would key what the module freezes. The resident save then fails and takes the Gradle path.
      val installedFrozen = literalFrozenFrom?.let { f ->
        runCatching { LiteralFrozenTable.parse(f.readText()) }.getOrNull()
          ?: error("[HotSwan v2] literalFrozenFrom=${f.path} is not a literal frozen table this plugin reads")
      }.orEmpty()
      val lit = LiteralWrapTransformer(pluginContext, installedFrozen)
      lit.transform(moduleFragment)
      if (lit.wrappedLiterals > 0) {
        System.out.println(
          "[HotSwan v2] literal-wrap: ${lit.wrappedLiterals} literal(s) wrapped " +
            "across ${lit.seenComposableFns} composable fn(s)",
        )
      }
      // Record which literals actually became wrappers (only the compiler knows), so the IDE does
      // not send patches no wrapper reads. Anchored by source path on Kotlin/Native. Best effort.
      // Not `manifestDir`, which anchors the cross-module surface.
      runCatching {
        (sidecarBuildDir?.let { File(it, LiteralKeyManifest.RELATIVE_DIR) } ?: LiteralKeyManifest.dirForAny(lit.wrappedKeysByFile.keys, outputDirectory))
          ?.let { keysDir ->
            LiteralKeyManifest.writeAll(keysDir, lit.wrappedKeysByFile)
            // Beside the keys, from the same pass: what froze, so a later resident unit knows it.
            LiteralFrozenTable.write(File(keysDir.parentFile, LiteralFrozenTable.FILE_NAME), lit.frozenTable)
              ?.let { System.out.println("[HotSwan v2] literal frozen table not written: $it") }
            // The shared directory is no compile's declared output, so a build-cache restore leaves
            // it as the last writer left it. A copy under this compile's own scope, which it
            // declares as an output, comes back with a cache hit. The shared copy stays for older
            // readers.
            LiteralKeyManifest.scopedDir(keysDir, literalKeysScope)?.let { scoped ->
              LiteralKeyManifest.writeAll(scoped, lit.wrappedKeysByFile)
              LiteralFrozenTable.write(File(scoped, LiteralFrozenTable.FILE_NAME), lit.frozenTable)
                ?.let { System.out.println("[HotSwan v2] literal frozen table not written in its scope: $it") }
            }
          }
      }
      // The cross-module surface stays anchored on the class output directory.
      val manifestDir = outputDirectory
      // What this module can put inside a downstream module's bytecode: inline bodies and const
      // values. The reload uses it to decide whether pushing only the edited module is safe (see
      // [CrossModuleSurface]). Written on every compile, because a surface that exists only
      // sometimes cannot be trusted.
      if (manifestDir != null) {
        runCatching {
          val surfaceFile = sidecarBuildDir?.let { File(it, CrossModuleSurface.RELATIVE_PATH) } ?: CrossModuleSurface.outputFileFor(manifestDir)
          surfaceFile.parentFile?.mkdirs()
          surfaceFile.writeText(CrossModuleSurface.serialize(CrossModuleSurface.surfaceOf(moduleFragment)))
        }
      }
      // Resource-wrap pass: wraps `stringResource(R.string.X)` and friends with
      // `Interpreter.resourceString("res:string:X", default = <originalCall>)`. Same gate and
      // channel as literals; independent of the literal pass, and before the dispatch rewrite so
      // the wrappers land in original bodies and `_INTERP` siblings.
      val res = ResourceWrapTransformer(pluginContext)
      res.transform(moduleFragment)
      if (res.wrappedCalls > 0) {
        System.out.println(
          "[HotSwan v2] resource-wrap: ${res.wrappedCalls} resource call(s) wrapped",
        )
      }
    }
    // Dispatch rewrite plus sibling emission, gated by [dispatchRewriteEnabled] (default false).
    // They must happen together: siblings without rewritten bodies are dead weight, and rewritten
    // bodies without siblings fail at runtime ("class not registered").
    //
    // Rewrite first, which stashes the original bodies in `splitter.originalBodies` for the sibling
    // copy; siblings do not exist yet, so the rewrite cannot walk them.
    if (dispatchRewriteEnabled) {
      val splitter = ClassSplitter(pluginContext, excludePatterns, instrumentObjects, keepCompiledBodies)
      val rewriteStats = splitter.rewriteUserClassBodies(moduleFragment)
      val emitStats = splitter.emitInterpSiblings(moduleFragment)
      val keptCompiled = splitter.keepCompiledBodiesBehindStubs()
      if (keptCompiled > 0) {
        messageCollector.report(
          CompilerMessageSeverity.INFO,
          "[HotSwan v2] $keptCompiled rewritten method(s) keep their compiled body behind the dispatch guard",
        )
      } else if (splitter.compiledBodiesUnsupported()) {
        // INFO, not a warning: under `allWarningsAsErrors` a warning fails the user's build (#27).
        messageCollector.report(
          CompilerMessageSeverity.INFO,
          "[HotSwan v2] the interpreter-runtime on this module's classpath has no Interpreter.dispatchReady " +
            "(older than this plugin), so rewritten methods stay dispatch-only and fail in Compose Preview. " +
            "Use the interpreter-runtime version that matches the HotSwan Gradle plugin.",
        )
      }
      if (rewriteStats.seenClasses > 0 || emitStats.seenUserClasses > 0) {
        // One-line summary, visible with `./gradlew :app:compileDebugKotlin --info`.
        System.out.println(
          "[HotSwan v2] ${rewriteStats.rewrittenMethods}/${rewriteStats.seenMethods} " +
            "methods rewritten on ${rewriteStats.seenClasses} user classes " +
            "(${rewriteStats.skippedMethods} skipped); " +
            "${emitStats.emittedSiblings}/${emitStats.seenUserClasses} " +
            "_INTERP siblings emitted (${emitStats.skippedByFilter} skipped, " +
            "${emitStats.droppedEmptySiblings} dropped-empty), " +
            "${emitStats.copiedMethods} methods copied " +
            "(${emitStats.copiedComposable} @Composable; skipped: ${emitStats.skippedByTypeParam} typeparam, " +
            "${emitStats.skippedBySuper} super, ${emitStats.skippedByVisibility} visibility, " +
            "${emitStats.skippedByNestedClass} nested-class, " +
            "${emitStats.skippedByReceiverlessCall} receiverless-call), " +
            "${emitStats.copiedFields} fields copied " +
            "(skipped: ${emitStats.skippedFieldsNoBacking} no-backing, " +
            "${emitStats.skippedFieldsNoInit} no-init, " +
            "${emitStats.skippedFieldsStatic} static, " +
            "${emitStats.skippedFieldsCtorParam} ctor-param, " +
            "${emitStats.skippedFieldsElidedDelegate} elided-delegate" +
            // "0 elided-delegate" only means something while the compiler answers the question; say
            // so when it does not, instead of reporting a zero that means "never asked".
            (JvmDelegateElision.unavailableReason?.let { " [UNANSWERED: $it]" } ?: "") +
            "), ${emitStats.skippedCtorHelperElidedDelegateWrites} " +
            "elided-delegate ctor-helper stores skipped",
        )
      }
      // Surface the skipped classes. Each was left native (bodies restored, build succeeds) and
      // recorded: one INFO line per skip plus the machine-readable JSON. The write is best effort,
      // and the test sink, if any, mirrors the records.
      reportSkips(pluginContext, splitter.skipRecords)
      // The same refusals in a form the IDE can act on: the lines above are hidden by the IDE's
      // `-q`. Written per source file, so an incremental compile cannot erase a file it did not
      // compile, and keyed by `sourceHash`, so a stale sidecar is detectable.
      writeRefusalManifests(moduleFragment, splitter.skipRecords, adapterDeclines)
    }
    // Suspend-lambda inventory: a read-only module walk whose only output is a `println`, visible
    // only under Gradle's `--info` (the IDE runs Gradle with `-q`). Off by default; the system
    // property turns it on.
    if (suspendLambdaInventoryEnabled()) {
      SuspendLambdaShimGen(pluginContext).transform(moduleFragment)
    }
    // File-local promotion, then the delta install entry, last: the entry must copy the final
    // bodies (after the literal and resource passes), and promotion runs after every manifest above
    // has recorded the original names. Promotion is gated to the iOS simulator dynamic-cache build.
    if (promoteFileLocalRefs) {
      // ...plus what a carried declaration names (see
      // [DeltaFileLocalPromotion.promotionSetForCarried]): no adapted body reads those.
      val set = DeltaFileLocalPromotion.promotionSetOf(adaptedBaselines) +
        DeltaFileLocalPromotion.promotionSetForCarried(moduleFragment, deltaAbsentDecls.toSet())
      val collision = DeltaFileLocalPromotion.collisionOf(set)
      // Before `promote`, which renames what it promotes.
      val bySource = if (collision == null) DeltaFileLocalPromotion.namesBySource(set) else null
      val promoted = if (collision == null) DeltaFileLocalPromotion.promote(set) else null
      reportPromotion(pluginContext, adaptedBaselines.size, set.size, promoted, collision)
      // ...and to a sidecar, so the host can diff it against a baseline. See
      // [AdapterSubjectsManifestWriter.PROMOTION_RELATIVE_PATH].
      runCatching {
        val sourcePath = moduleFragment.files.firstOrNull {
          AdapterSubjectsManifestWriter.canAnchorModuleBuildDir(it.fileEntry.name)
        }?.fileEntry?.name ?: moduleFragment.files.firstOrNull()?.fileEntry?.name
        (sidecarBuildDir?.let { File(it, AdapterSubjectsManifestWriter.PROMOTION_RELATIVE_PATH) } ?: AdapterSubjectsManifestWriter.promotionOutputFileFor(sourcePath, outputDirectory))?.let {
          AdapterSubjectsManifestWriter.writePromotion(it, promoted, collision, bySource)
        }
      }
    }
    if (deltaInstallDecls.isNotEmpty()) {
      // A delta build only; the entry was declared by [FirDeltaEntryGenerationExtension]. The
      // returned count is unused: the host has no channel to read it, and `inject` is all or
      // nothing.
      DeltaInstallEntryInjector(
        pluginContext = pluginContext,
        messageCollector = messageCollector,
        requestedSubjectKeys = deltaInstallDecls,
        absentDeclKeys = deltaAbsentDecls.toSet(),
        adaptedSubjectKeys = m1AdaptedSubjectKeys.orEmpty().toSet(),
        valueBaselineRefusals = valueBaselineRefusals,
        literalOverlayDrop = deltaLiteralOverlayDrop,
      ).inject(moduleFragment, adaptedBaselines, adapterDeclines)
    }
  }

  /**
   * Reports the promotion result through the `MessageCollector`, never `System.out`: the Kotlin
   * daemon swallows a compiler plugin's stdout. A refusal is a `STRONG_WARNING` naming the
   * collision, because it means every save takes the full reload; a successful promotion is `INFO`,
   * since it runs on every simulator build.
   *
   * Pure formatting; `RealComposeDeltaHoistedLambdaTest` pins the counts.
   */
  private fun reportPromotion(
    pluginContext: IrPluginContext,
    adapted: Int,
    candidates: Int,
    promoted: List<String>?,
    collision: String?,
  ) {
    val message = if (promoted == null) {
      "reload delta file-local promotion REFUSED — $collision"
    } else {
      "reload delta file-local promotion: ${promoted.size}/$candidates declaration(s) promoted from " +
        "$adapted adapted composable(s)"
    }
    runCatching {
      messageCollector.report(
        if (promoted == null) CompilerMessageSeverity.STRONG_WARNING else CompilerMessageSeverity.INFO,
        "[HotSwan v2] $message",
      )
    }
  }

  /**
   * Writes the reloadable-adapter subject manifest ([AdapterSubjectsManifestWriter]). Every
   * candidate path is tried until one resolves; if none does, or the write fails, the file is
   * deleted and the problem reported, because the gates handle a missing file (warm restart) but
   * would trust a stale one.
   */
  private fun writeAdapterSubjectsManifest(
    moduleFragment: IrModuleFragment,
    adapted: Set<IrSimpleFunction>,
    subjectKeys: List<String>?,
    pluginContext: IrPluginContext,
  ) {
    // Candidates in preference order (each adapted composable's source path, then every module
    // file); the first that resolves wins. `outputDirectory` (JVM only, null on Kotlin/Native) is
    // last.
    val outputFile = runCatching {
      val candidates = adapted.asSequence().mapNotNull { it.fileOrNull?.fileEntry?.name } +
        moduleFragment.files.asSequence().map { it.fileEntry.name }
      sidecarBuildDir?.let { File(it, AdapterSubjectsManifestWriter.RELATIVE_PATH) } ?: candidates.filter { it.isNotBlank() }
        .firstNotNullOfOrNull { AdapterSubjectsManifestWriter.outputFileFor(it, null) }
        ?: AdapterSubjectsManifestWriter.outputFileFor(null, outputDirectory)
    }.getOrNull()
    if (outputFile == null || subjectKeys == null) {
      // An unresolvable path means a previous build's sidecar cannot be found to delete. Say so: it
      // is the one case where the gates may trust stale data.
      runCatching {
        messageCollector.report(
          CompilerMessageSeverity.STRONG_WARNING,
          "[HotSwan v2] could not resolve a `${AdapterSubjectsManifestWriter.RELATIVE_PATH}` path for this " +
            "module (no source-file anchor and no class-output dir), so the reloadable-adapter SUBJECT " +
            "manifest was NOT refreshed. Any manifest an earlier build left is now STALE, and the iOS " +
            "fast-path/IDE pre-gates read it as current — they may take the link-free fast path for a " +
            "binary that has no reload sites, which looks like a hot reload that applied but changed " +
            "nothing. A clean build clears it.",
        )
      }
      return
    }
    runCatching {
      AdapterSubjectsManifestWriter.write(outputFile, subjectKeys)
    }.onFailure { e ->
      val cleared = runCatching { !outputFile.exists() || outputFile.delete() }.getOrDefault(false)
      runCatching {
        messageCollector.report(
          CompilerMessageSeverity.STRONG_WARNING,
          "[HotSwan v2] failed to write the reloadable-adapter SUBJECT manifest " +
            "(${e::class.simpleName}: ${e.message}) — " +
            if (cleared) {
              "deleted ${outputFile.absolutePath} so no earlier build's subject list can be read as this " +
                "build's; hot reload falls back to the conservative warm-restart leg."
            } else {
              "AND could not delete ${outputFile.absolutePath}, which now holds an EARLIER build's subject " +
                "list and will be trusted as current. Run a clean build."
            },
        )
      }
    }
  }

  /**
   * IR sentinel: if [moduleFragment] has any `@Composable` function, at least one must carry the
   * synthetic `$composer` parameter added by Compose's IR phase. If none does, this plugin ran
   * before Compose, which the Gradle-side guard normally catches but convention plugins can bypass.
   *
   * Modules without any `@Composable` skip the check.
   */
  private fun runComposeIrSentinel(moduleFragment: IrModuleFragment) {
    var foundComposable = false
    var foundComposerParam = false
    // The verdict is `foundComposable && !foundComposerParam`, so once a composer parameter is seen
    // it can no longer change and the walk stops. A healthy module stops at its first lowered
    // composable; a mis-ordered one walks everything, which is fine because it is about to fail the
    // build.
    //
    // `foundComposable` alone must not prune: a module can have composables and still miss every
    // composer parameter, which is exactly the violation.
    val prune = composeSentinelShortCircuitEnabled()
    val visitor = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (prune && foundComposerParam) return
        element.acceptChildrenVoid(this)
      }
      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        if (prune && foundComposerParam) return
        val isComposable = declaration.annotationsCompat.any { ann ->
          ann.type.classFqName?.asString() == COMPOSABLE_FQN
        }
        if (isComposable) {
          foundComposable = true
          val regular = declaration.parameters.filter { it.kind == IrParameterKind.Regular }
          if (regular.any { it.name.asString() == COMPOSER_PARAM_NAME }) {
            foundComposerParam = true
          }
        }
        if (prune && foundComposerParam) return
        declaration.acceptChildrenVoid(this)
      }
    }
    moduleFragment.acceptChildrenVoid(visitor)
    if (foundComposable && !foundComposerParam) {
      throw IllegalStateException(
        "Plugin order violation: HotSwan v2 interpreter-compiler ran before the Compose Compiler " +
          "Plugin. @Composable functions exist in this module but none carry the synthetic " +
          "`\$composer` parameter that Compose's IR phase normally adds. Apply " +
          "`org.jetbrains.kotlin.plugin.compose` BEFORE " +
          "`com.github.skydoves.compose.hotswan.compiler` in the consuming " +
          "module's Gradle plugins block. The Gradle-side guard normally catches this; if " +
          "you're seeing this IR-side error, plugin order may have been overridden by a " +
          "convention plugin's `apply(plugin = ...)` ordering.",
      )
    }
  }

  /**
   * Fail-safe reporter: for each of [records] (a class the guard could not safely sibling, left
   * native while the build succeeds), emits one `INFO` line, then writes the machine-readable
   * JSON to `<module>/build/generated/hotswan-v2/skipped-patterns.json`. Also mirrors the records
   * into the test sink when present.
   *
   * `INFO`, not a warning: a skip is a limitation of valid user code, and kotlinc's `-Werror` counts
   * `WARNING` and `STRONG_WARNING` alike, so a warning failed every `allWarningsAsErrors` module with
   * a generic function (#27). The IDE reads the refusal manifest instead.
   *
   * The report loop and the JSON write are guarded separately: a diagnostic failure (such as a
   * read-only build dir) must never fail a build that otherwise succeeded.
   */
  private fun reportSkips(pluginContext: IrPluginContext, records: List<SkipRecord>) {
    skipRecordSink?.addAll(records)
    if (records.isEmpty()) return
    val collector = messageCollector
    for (r in records) {
      collector.report(
        CompilerMessageSeverity.INFO,
        "[HotSwan v2] SKIPPED ${r.fqClassName} (${r.reasonCode.code}) — " +
          "not hot-reloadable; ${r.detail}",
      )
    }
    val dir = outputDirectory ?: return
    runCatching {
      val out = SkipLogWriter.write(sidecarBuildDir?.let { File(it, SkipLogWriter.RELATIVE_PATH) } ?: SkipLogWriter.outputFileFor(dir), records)
      collector.report(
        CompilerMessageSeverity.INFO,
        "[HotSwan v2] wrote ${records.size} skip record(s) to ${out.absolutePath}",
      )
    }.onFailure {
      collector.report(
        CompilerMessageSeverity.WARNING,
        "[HotSwan v2] could not write skipped-patterns.json (${it.message}); " +
          "the ${records.size} per-class SKIPPED line(s) above (`--info`) remain authoritative.",
      )
    }
  }

  /**
   * Writes one [SkipManifest] per visited source file. An empty manifest means "looked, refused
   * nothing", distinct from a missing one ("unknown"). Records without a source file stay only in
   * `skipped-patterns.json`. Best effort.
   */
  private fun writeRefusalManifests(
    moduleFragment: IrModuleFragment,
    records: List<SkipRecord>,
    /**
     * The adapter declines of the same round. They join the per-file manifest, so the IDE warning
     * also covers a composable the injector refused to make a reload site, gated by
     * [AdapterSkipReasonCode.reportedToUser] like the class refusals.
     */
    adapterDeclines: List<AdapterExclusionRecord>,
  ) {
    val dir = outputDirectory ?: return
    runCatching {
      val byFile = LinkedHashMap<String, MutableList<SkipManifest.Refusal>>()
      for (file in moduleFragment.files) {
        val path = runCatching { file.fileEntry.name }.getOrNull() ?: continue
        byFile.getOrPut(path) { mutableListOf() }
      }
      for (record in records) {
        val path = record.sourceFile ?: continue
        byFile.getOrPut(path) { mutableListOf() } += SkipManifest.refusalOf(record)
      }
      for (decline in adapterDeclines) {
        if (!decline.reasonCode.reportedToUser) continue
        val path = decline.sourceFile ?: continue
        byFile.getOrPut(path) { mutableListOf() } += SkipManifest.refusalOf(decline)
      }
      SkipManifest.writeAll(sidecarBuildDir?.let { File(it, SkipManifest.RELATIVE_DIR) } ?: SkipManifest.dirFor(dir), byFile)
    }
  }

  internal companion object {
    private const val COMPOSABLE_FQN: String = "androidx.compose.runtime.Composable"
    private const val COMPOSER_PARAM_NAME: String = "\$composer"

    /**
     * Stop the sentinel's module walk once its verdict can no longer change. On by default; the off
     * arm keeps the full walk reachable from tests.
     */
    private const val COMPOSE_SENTINEL_SHORT_CIRCUIT_ENABLED: Boolean = true

    /** Test-only override for [COMPOSE_SENTINEL_SHORT_CIRCUIT_ENABLED]. */
    private const val COMPOSE_SENTINEL_SHORT_CIRCUIT_PROPERTY: String =
      "hotswan.test.composeSentinelShortCircuit"

    /**
     * The suspend-lambda inventory ([SuspendLambdaShimGen]). Off: its only output is a `println`
     * the IDE never shows (see the call site).
     */
    private const val SUSPEND_LAMBDA_INVENTORY_ENABLED: Boolean = false

    /** Override for [SUSPEND_LAMBDA_INVENTORY_ENABLED]. */
    private const val SUSPEND_LAMBDA_INVENTORY_PROPERTY: String =
      "hotswan.test.suspendLambdaInventory"

    private fun suspendLambdaInventoryEnabled(): Boolean =
      when (System.getProperty(SUSPEND_LAMBDA_INVENTORY_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> SUSPEND_LAMBDA_INVENTORY_ENABLED
      }

    private fun composeSentinelShortCircuitEnabled(): Boolean =
      when (System.getProperty(COMPOSE_SENTINEL_SHORT_CIRCUIT_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> COMPOSE_SENTINEL_SHORT_CIRCUIT_ENABLED
      }
  }

  /**
   * Reports the memo sites the adapter could not make one slot per capture, and which of them
   * withdrew the shared key of their group ([GroupKeyStabilizer]): a group key, or an inline
   * content wrapper's, which is then opened under a key the interpreted body never uses. The rest
   * sit in groups that share no key.
   */
  private fun reportMemoDeclines(
    declines: List<ReloadableAdapterInjector.MemoKeyDecline>,
    withdrawing: Set<ReloadableAdapterInjector.MemoKeyDecline>,
    pluginContext: IrPluginContext,
  ) {
    if (declines.isEmpty()) return
    val shown = (declines.filter { it in withdrawing } + declines.filterNot { it in withdrawing }).take(8).joinToString("; ") { d ->
      "${d.function.substringAfterLast('.')}@${d.start}..${d.end} ${d.reason}" + if (d in withdrawing) " [WITHDREW A SHARED KEY]" else ""
    }
    runCatching {
      messageCollector.report(
        CompilerMessageSeverity.INFO,
        "[HotSwan v2] memo declines: ${declines.size}, ${withdrawing.size} withdrew the shared key of their group [$shown]",
      )
    }
  }
}
