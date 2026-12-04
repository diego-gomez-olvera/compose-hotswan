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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithName
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrAnnotation
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.dump
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import java.io.File

/**
 * Writes the op-stream manifest (`<module>/build/generated/hotswan-v2/op-stream-manifest.json`). Registered only with
 * `emitOpStreamManifest=true`; runs before Compose lowering and only reads IR, apart from the optional
 * `@HotSwanGroupKeys` annotation ([groupKeys]).
 *
 * - `composables[]`: every eligible `@Composable` (top-level or a member of a named class, keyed by
 *   [OpStreamProducer.stableKey]) whose body [OpStreamProducer] can convert. A body that bails is simply absent.
 * - `reloadableDecls[]`: a fingerprint for every top-level declaration, so the silent-stale gate can refuse the socket
 *   fast path when a changed declaration is not a covered composable. A covered composable hashes its op-stream plus
 *   its signature span (defaults are not in the op-stream); anything else hashes its source span.
 * - `build`: a [ManifestStamp] over every source file this compile read, so the reload task can prove the manifest is
 *   not older than the edit on disk.
 *
 * It must never leave a stale manifest: if the walk or the write throws, the previous file is deleted (absence is
 * detectable, staleness is not); if no anchor resolves, a warning is reported and the stamp catches any old file; a
 * declaration that throws is contained and marked in the stamp's `status`. The file is written on every enabled
 * compile, even when every body bails, and no failure ever breaks the compile.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
public class OpStreamManifestExtension(
  private val outputDirectory: File?,
  /** Replaces the module's `build/` for both sidecars this pass writes; `null` keeps the source-path anchor. */
  private val sidecarBuildDir: File? = null,
  /** How the streams account for Compose's lambda memoization; `null` accounts for none. */
  private val memo: OpStreamProducer.MemoModel? = null,
  /**
   * Keys each converted body's groups and names them on it (`@HotSwanGroupKeys`) for the compiler plugin to copy into the
   * compiled body. The pass's only IR write, done only when the runtime has the annotation.
   */
  private val groupKeys: Boolean = false,
  /** Builds every non-inline content as a `ComposableLambdaImpl` ([OpStreamProducer.bodyToOpStream]). */
  private val wrapContent: Boolean = false,
  /** Salts every group key with its own-slot layout ([OpStreamProducer.bodyToOpStream]). */
  private val layoutKeys: Boolean = false,
  /** Wraps each inline callee's content in a layout-keyed group on both bodies ([OpStreamProducer]). */
  private val inlineWrap: Boolean = false,
  /** Keys each composable conditional's arms by their condition, not their ordinal ([OpStreamProducer]). */
  private val elementKeys: Boolean = false,
  /** A group named by the call around each compiled call that writes into its caller's group. */
  private val callGroups: Boolean = false,
  /** Groups the effect calls too, under a key salted with their keys and block ([OpStreamProducer.bodyToOpStream]). */
  private val effectGroups: Boolean = false,
  /** Read keyed literals through the patch overlay and list each covered row's constant reads ([ReloadableDecl.blindLiterals]). */
  private val literalReads: Boolean = false,
  /** The ids the installed app registered (resident save); a file-private callee outside them is expanded, not called. */
  private val installedIds: Set<Int>? = null,
  /** Why the requested installed ids could not be read, reported once; the save's own audit then refuses. */
  private val installedIdsUnreadable: String? = null,
  /**
   * Whether Compose runs with strong skipping ([ComposeStrongSkipping.read]); null when unreadable (then assumed on, with
   * [strongSkippingUnreadable] saying why). When off, keys are not shared with the compiled body (see [sharesKeys]).
   */
  private val strongSkipping: Boolean? = true,
  private val strongSkippingUnreadable: String? = null,
  /** The compile's diagnostics, from the registrar's configuration. */
  private val messageCollector: MessageCollector,
) : IrGenerationExtension {

  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    // Without the runtime's annotation the compiled body cannot take the keys, and a key only the interpreted body
    // carries changes nothing, so the conversion keys nothing either.
    val groupKeysCtor = if ((groupKeys || inlineWrap || callGroups) && memo != null) {
      @Suppress("DEPRECATION")
      runCatching { pluginContext.referenceClass(GROUP_KEYS_CLASS_ID)?.owner?.primaryConstructor }.getOrNull()
    } else {
      null
    }
    if ((groupKeys || inlineWrap || callGroups) && memo != null && groupKeysCtor == null) {
      // A warning only for what the user asked for (group keys are opt-in): the inline wrap is on by default, and a
      // feature nobody asked for must not fail a build that treats warnings as errors.
      report(
        pluginContext,
        if (groupKeys) CompilerMessageSeverity.WARNING else CompilerMessageSeverity.INFO,
        "[HotSwan v2] the HotSwan runtime on this module's classpath has no `${GROUP_KEYS_CLASS_ID.asSingleFqName()}`, " +
          "so the compiled bodies cannot take the interpreted bodies' keys: " +
          (if (groupKeys) "the group keys asked for are off (a first reload re-creates the state under arms, loops and contents), and " else "") +
          "an inline content (`Column {}`) keeps no layout key, so a reload that adds a `remember` inside one can read its " +
          "neighbour's state, and a call such as `rememberLazyListState()` keeps no group of its own, so a reload that " +
          "adds a line above one can read another's slots. Update the HotSwan runtime to the plugin's version to restore them.",
      )
    }
    // Resolve the output anchor before anything can throw: every failure path below needs to know whether a previous
    // manifest is still on disk ([discardStaleManifest]).
    val outputFile = runCatching { outputFileFor(moduleFragment) }.getOrNull()
    if (outputFile == null) {
      // No file to overwrite and none to delete, so report it: a silent return would let a previous build's manifest
      // answer for this one.
      report(
        pluginContext,
        CompilerMessageSeverity.STRONG_WARNING,
        "[HotSwan v2] could not resolve this module's build dir, so NO op-stream manifest was written for " +
          "this compile. If an older manifest is still on disk, instant (iOS) reload will refuse it as " +
          "not-from-this-build and fall back to the full reload rather than report a false success.",
      )
      return
    }
    try {
      // One walk object, so the subject set, covered spans and counters cannot drift apart.
      val walk = ManifestWalk(groupKeysCtor, pluginContext)
      walk.visit(moduleFragment)
      installedIdsUnreadable?.let {
        report(
          pluginContext,
          CompilerMessageSeverity.INFO,
          "[HotSwan v2] the ids the running app registered could not be read ($it), so a private composable added since " +
            "its install reloads through the compiled delta instead of instantly.",
        )
      }
      walk.callersFailure?.let {
        report(
          pluginContext,
          CompilerMessageSeverity.INFO,
          "[HotSwan v2] the references to a file's private declarations could not be read ($it), so an edit that adds " +
            "or removes one there reloads through the compiled delta instead of instantly.",
        )
      }
      if (walk.subjectCount > 0) {
        strongSkippingNote(strongSkipping, strongSkippingUnreadable, memo, groupKeys, inlineWrap, groupKeysCtor != null)
          ?.let { (severity, message) -> report(pluginContext, severity, message) }
      }
      val entries = walk.entries
      val reloadableDecls = walk.reloadableDecls
      val sourceTextByFile = walk.sourceTextByFile
      val containedFailures = walk.containedFailures
      val exclusions = walk.exclusions
      val subjectCount = walk.subjectCount
      val coveredCount = walk.coveredCount
      // Hashes every source file this compile read; see [ManifestStamp].
      val stamp = buildStamp(moduleFragment, sourceTextByFile, containedFailures)
      if (containedFailures > 0) {
        report(
          pluginContext,
          CompilerMessageSeverity.STRONG_WARNING,
          "[HotSwan v2] $containedFailures top-level declaration(s) threw while being fingerprinted and " +
            "were dropped from the op-stream manifest. The manifest is marked " +
            "`${OpStreamManifestWriter.STAMP_STATUS_PARTIAL_WALK}`, so instant (iOS) reload will refuse it " +
            "and fall back to the full reload instead of reporting a success it cannot back up. This is a " +
            "HotSwan gap, not something to fix in your code.",
        )
      }
      OpStreamManifestWriter.write(outputFile, entries, reloadableDecls, stamp)
      // Outside the write's failure boundary: a diagnostic failure must not delete a good manifest.
      runCatching {
        reportExclusions(moduleFragment, pluginContext, exclusions, subjectCount, coveredCount)
      }
    } catch (t: Throwable) {
      // Nothing was written; delete any previous manifest, since an absent one is detectable and a stale one is not.
      discardStaleManifest(pluginContext, outputFile, t)
    }
  }

  /**
   * The declaration walk, and the one place the subject set is decided. It also descends into named classes, so a member
   * `@Composable` is a subject keyed like a top-level one. Soundness rests on three rules:
   *
   * 1. The key is the adapter's: [OpStreamProducer.stableKey] omits the dispatch receiver on both sides, because a
   *    member's fqName already carries its class (pinned by `MemberSubjectKeyMirror`).
   * 2. It declines what the adapter declines: a member of an anonymous or local class has an ambiguous fqName
   *    ([isAddressableSubjectClass]), so it is recorded as [ProducerSkipReasonCode.UNADDRESSABLE_RECEIVER] and gets no
   *    `reloadableDecls[]` row (the gate diffs rows by key).
   * 3. The class row stays a sound fallback: it hashes the class span minus only the covered members
   *    ([classResidueFingerprint]), so editing anything else in the class still forces the fallback.
   */
  private inner class ManifestWalk(
    /** `HotSwanGroupKeys`' constructor when this compile keys groups, else null. */
    private val groupKeysCtor: IrConstructor?,
    private val pluginContext: IrPluginContext,
  ) {

    val entries: LinkedHashMap<Int, OpStreamModel> = LinkedHashMap()
    val reloadableDecls: ArrayList<ReloadableDecl> = ArrayList()

    /** Per-file source bytes, read once: decoded for span fingerprints, hashed as-is for the stamp. */
    val sourceTextByFile: HashMap<String, SourceFile?> = HashMap()

    /** One exclusion record per uncovered eligible `@Composable` subject ([ProducerExclusionsWriter]). */
    val exclusions: ArrayList<ProducerExclusionRecord> = ArrayList()

    var subjectCount: Int = 0
    var coveredCount: Int = 0

    /** The rows referencing each file-private declaration of the file being walked ([FilePrivateCallers]). */
    private var fileCallers: Map<IrDeclaration, Set<String>> = emptyMap()

    /** The first file whose callers could not be read, and why; its file-private rows then carry none. */
    var callersFailure: String? = null

    /** Declarations whose walk threw and was contained; non-zero marks the stamp as a partial walk. */
    var containedFailures: Int = 0

    /**
     * `filePath -> [startOffset, endOffset)` of every covered subject, subtracted by [classResidueFingerprint]. Recorded
     * where the `covered=true` row is appended, so a member that threw or bailed stays inside the class digest.
     */
    private val coveredSpansByFile: HashMap<String, MutableList<IntRange>> = HashMap()

    fun visit(moduleFragment: IrModuleFragment) {
      for (file in moduleFragment.files) {
        val filePath = runCatching { file.fileEntry.name }.getOrNull()
        // A file-private row without its callers is never admitted by the gate, the safe direction.
        fileCallers = runCatching { FilePrivateCallers.of(file) }.getOrElse { failure ->
          if (callersFailure == null) callersFailure = "${filePath?.let { File(it).name }}: $failure"
          emptyMap()
        }
        for (decl in file.declarations) {
          if (decl.startOffset == UNDEFINED_OFFSET) continue // skip compiler-synthetic declarations
          // Contained per declaration, so one bad declaration costs one row (declared in the stamp), never the manifest.
          val declOk = runCatching {
            when (decl) {
              is IrSimpleFunction -> emitFunction(decl, filePath)
              // A class is never carried itself, but may hold subjects; its members are walked before its residue row.
              is IrClass -> emitClass(decl, filePath)
              // Properties and other named declarations: a composable may depend on them, so they are fingerprinted.
              else -> emitOpaque(decl, filePath)
            }
          }.isSuccess
          if (!declOk) containedFailures++
        }
      }
    }

    /** The function arm, shared by top-level and member functions so both are keyed identically. */
    fun emitFunction(decl: IrSimpleFunction, filePath: String?) {
      // A `return` skips this declaration: this arm runs inside the caller's containment lambda.
      val key = OpStreamProducer.stableKey(decl) ?: return // no resolvable fq-name
      // Only a converted composable (eligible, funKey, supported body) is carried by the fast path.
      val eligible = OpStreamProducer.isEligibleComposable(decl)
      val funKey = if (eligible) OpStreamProducer.funKeyFor(decl) else null
      // Same model as `bodyToOpStream` on success (`ProducerDiagnosisParityTest`), plus every blocker when it bails.
      // Contained, so one composable's throw costs one exclusion record, never the manifest.
      val diagnosis = if (eligible) {
        runCatching {
          OpStreamProducer.bodyToOpStreamDiagnosed(
            decl,
            memo,
            groupKeys = groupKeys && sharesKeys(strongSkipping) && groupKeysCtor != null,
            wrapContent = wrapContent,
            layoutKeys = layoutKeys,
            // Only where the compiled lambda can open the same wrapper.
            inlineWrap = inlineWrap && groupKeysCtor != null,
            strongSkipping = sharesKeys(strongSkipping),
            elementKeys = elementKeys,
            // Only where the compiled body can open the same group.
            callGroups = callGroups && groupKeysCtor != null,
            installedIds = installedIds,
            literalReads = literalReads,
            effectGroups = effectGroups,
          )
        }.getOrNull()
      } else {
        null
      }
      val model = if (funKey != null) diagnosis?.model else null
      if (eligible) subjectCount++
      // An unconverted body still carries the source's call groups, so its compiled layout matches what a converted body
      // would have and a coverage flip can ride a delta.
      if (eligible && groupKeysCtor != null && (funKey == null || model == null)) {
        val callAnchors = runCatching {
          OpStreamProducer.callGroupAnchorsOf(decl, memo, callGroups, effectGroups)
        }.getOrNull()
        if (callAnchors != null && callAnchors.isNotEmpty()) {
          decl.annotations += groupKeysAnnotation(groupKeysCtor, callAnchors, pluginContext)
        }
      }
      if (funKey != null && model != null) {
        coveredCount++
        entries[funKey] = model
        val anchors = diagnosis?.anchors
        if (groupKeysCtor != null && anchors != null && anchors.isNotEmpty()) {
          decl.annotations += groupKeysAnnotation(groupKeysCtor, anchors, pluginContext)
        }
        // Read once: both digests below must describe the same characters.
        val span = signatureSpan(decl, filePath, sourceTextByFile)
        // What a literal patch reaches in this stream, when the compile reads literals through the overlay.
        val literalKeys = diagnosis?.literalKeys
        val readKeys = literalKeys?.let { OpStreamProducer.literalReadKeysOf(model).sorted() }
        reloadableDecls += ReloadableDecl(
          // Recorded by the compile that saw this declaration; see ReloadableDecl.source.
          source = filePath,
          key = key,
          // Op-stream plus signature span; see [OpStreamManifestWriter.coveredDeclFingerprintSource].
          fp = OpStreamManifestWriter.sha256Hex(
            OpStreamManifestWriter.coveredDeclFingerprintSource(model, span),
          ),
          covered = true,
          // Lets the gate see that a change is in the signature, which the op-stream cannot carry.
          sigFp = OpStreamManifestWriter.signatureFingerprint(span),
          callers = fileCallers[decl]?.toList(),
          // The keys a literal patch cannot reach in this stream: the wrap keyed them, but the stream reads constants.
          blindLiterals = if (literalKeys != null && readKeys != null) (literalKeys - readKeys.toSet()).sorted() else null,
          literalReads = readKeys,
          literalOwn = readKeys?.let { OpStreamProducer.ownLiteralKeysOf(decl, it) },
          literalForeign = if (readKeys != null) diagnosis?.literalForeign.orEmpty().sorted() else null,
        )
        // Recorded with the `covered=true` row, so the residue digest and the rows always agree.
        recordCoveredSpan(decl, filePath)
      } else {
        reloadableDecls += ReloadableDecl(
          // Recorded by the compile that saw this declaration; see ReloadableDecl.source.
          source = filePath,
          key = key,
          fp = sourceSpanFingerprint(decl, filePath, sourceTextByFile),
          covered = false,
          callers = fileCallers[decl]?.toList(),
        )
        if (eligible) {
          // No funKey is a different cause from any body bail, so it gets its own record.
          val blockers = if (funKey == null) {
            listOf(
              ProducerBail(
                ProducerSkipReasonCode.NO_FUN_KEY,
                "no resolvable fully-qualified name, so no stable funKey can route a stream here",
                null,
              ),
            )
          } else {
            // `diagnosis == null` means the producer threw; record that rather than an empty (reasonless) blocker list.
            diagnosis?.bails?.takeIf { it.isNotEmpty() } ?: listOf(
              ProducerBail(
                ProducerSkipReasonCode.UNCLASSIFIED,
                "the producer threw while converting this body; the manifest was written anyway",
                null,
              ),
            )
          }
          val primary = blockers.first()
          exclusions += ProducerExclusionRecord(
            key = key,
            fqName = decl.fqNameWhenAvailable?.asString() ?: decl.name.asString(),
            reasonCode = primary.reasonCode,
            detail = primary.detail,
            sourceFile = filePath,
            blockers = blockers,
          )
        }
      }
    }

    /** A declaration the fast path never carries (property, typealias, field): fingerprinted by its source span. */
    fun emitOpaque(decl: IrDeclaration, filePath: String?) {
      val key = (decl as? IrDeclarationWithName)?.fqNameWhenAvailable?.asString() ?: return
      reloadableDecls += ReloadableDecl(
        // Recorded by the compile that saw this declaration; see ReloadableDecl.source.
        source = filePath,
        key = key,
        fp = sourceSpanFingerprint(decl, filePath, sourceTextByFile),
        covered = false,
        callers = fileCallers[decl]?.toList(),
      )
    }

    /**
     * A top-level class: walk members for subjects, then take its own residue row (the order matters). A class with no
     * fqName is skipped entirely; a nested class gets no row because its span lives in this one's residue.
     */
    fun emitClass(cls: IrClass, filePath: String?) {
      val key = cls.fqNameWhenAvailable?.asString() ?: return
      visitMembers(cls, filePath, addressable = isAddressableSubjectClass(cls), depth = 0)
      reloadableDecls += ReloadableDecl(
        // Recorded by the compile that saw this declaration; see ReloadableDecl.source.
        source = filePath,
        key = key,
        fp = classResidueFingerprint(cls, filePath),
        covered = false,
      )
    }

    /**
     * Descends one class body. Only `@Composable` functions become subjects; everything else stays in the class residue.
     * Unaddressability is inherited by nested classes. Contained per member, like the top-level loop.
     */
    private fun visitMembers(cls: IrClass, filePath: String?, addressable: Boolean, depth: Int) {
      if (depth >= MAX_NESTED_CLASS_DEPTH) return
      for (member in cls.declarations) {
        if (member.startOffset == UNDEFINED_OFFSET) continue // skip compiler-synthetic declarations
        val ok = runCatching {
          when (member) {
            is IrSimpleFunction -> emitMemberComposable(member, filePath, addressable)
            is IrClass -> visitMembers(
              member,
              filePath,
              addressable = addressable && isAddressableSubjectClass(member),
              depth = depth + 1,
            )
            else -> Unit
          }
        }.isSuccess
        if (!ok) containedFailures++
      }
    }

    /**
     * One member function: a subject for a source-written `@Composable` of an addressable class, an exclusion record for an
     * unaddressable one, nothing otherwise. `origin == DEFINED` matches `ReloadableAdapterInjector.isAdapterCandidate`:
     * fake overrides, `$default` bridges and lowered lambdas are not user code.
     */
    private fun emitMemberComposable(fn: IrSimpleFunction, filePath: String?, addressable: Boolean) {
      if (fn.origin != IrDeclarationOrigin.DEFINED) return
      if (!OpStreamProducer.isEligibleComposable(fn)) return
      if (addressable) {
        emitFunction(fn, filePath)
        return
      }
      // No `reloadableDecls[]` row: the key is ambiguous, and the gate diffs rows by key. The enclosing declaration's span
      // still covers this member.
      subjectCount++
      val fqName = fn.fqNameWhenAvailable?.asString() ?: fn.name.asString()
      val detail =
        "`$fqName` is a member of an anonymous or local class, whose fq-name does not uniquely identify " +
          "it within its file, so no collision-free funKey can be formed — no op-stream is emitted for it " +
          "(the adapter refuses the same shape, for the same reason)."
      exclusions += ProducerExclusionRecord(
        key = OpStreamProducer.stableKey(fn) ?: fqName,
        fqName = fqName,
        reasonCode = ProducerSkipReasonCode.UNADDRESSABLE_RECEIVER,
        detail = detail,
        sourceFile = filePath,
        blockers = listOf(
          ProducerBail(ProducerSkipReasonCode.UNADDRESSABLE_RECEIVER, detail, null),
        ),
      )
    }

    /** Records [decl]'s `[startOffset, endOffset)` as a hole an enclosing class's residue digest subtracts. */
    private fun recordCoveredSpan(decl: IrDeclaration, filePath: String?) {
      if (filePath == null) return
      val start = decl.startOffset
      val end = decl.endOffset
      if (start < 0 || end <= start) return
      coveredSpansByFile.getOrPut(filePath) { ArrayList() } += start until end
    }

    /**
     * The class row's fingerprint: the class span minus the spans of covered members, prefixed with the holes' relative
     * positions. Covered members are already described exactly by their own rows; everything else (helpers, properties,
     * `init`, constructors, enum entries, whitespace) still moves this row, and so does adding or removing a covered
     * member. With no holes it is the plain [sourceSpanFingerprint].
     */
    private fun classResidueFingerprint(cls: IrClass, filePath: String?): String {
      val start = cls.startOffset
      val end = cls.endOffset
      val holes = filePath?.let { coveredSpansByFile[it] }.orEmpty()
        .filter { it.first >= start && it.last < end }
        .sortedBy { it.first }
      if (holes.isEmpty()) return sourceSpanFingerprint(cls, filePath, sourceTextByFile)
      val text = filePath?.let { sourceFile(it, sourceTextByFile) }?.text
        ?: return OpStreamManifestWriter.sha256Hex("unknown:${safeDump(cls)}")
      if (start < 0 || start > end || end > text.length) {
        return OpStreamManifestWriter.sha256Hex("dump:${safeDump(cls)}")
      }
      val sb = StringBuilder("holes:")
      var cursor = start
      for (hole in holes) {
        // Nested in (or overlapping) a hole already removed.
        if (hole.first < cursor) continue
        sb.append(hole.first - start).append('-').append(hole.last - start).append(',')
        cursor = hole.last + 1
      }
      sb.append('\n')
      cursor = start
      for (hole in holes) {
        if (hole.first < cursor) continue
        sb.append(text, cursor, hole.first)
        cursor = hole.last + 1
      }
      sb.append(text, cursor, end)
      return OpStreamManifestWriter.sha256Hex(sb.toString())
    }
  }

  /**
   * The manifest file, or null when no anchor resolves. Anchors on any module file's source path (works on Kotlin/Native)
   * with [outputDirectory] as the fallback, never on a converted composable's file, so the manifest is rewritten even when
   * every body bails. Resolved before the walk so failure paths know which file to delete.
   */
  private fun outputFileFor(moduleFragment: IrModuleFragment): File? =
    sidecarBuildDir?.let { File(it, OpStreamManifestWriter.RELATIVE_PATH) } ?: moduleFragment.files.asSequence()
      .mapNotNull { runCatching { it.fileEntry.name }.getOrNull() }
      .filter { it.isNotBlank() }
      .firstNotNullOfOrNull { OpStreamManifestWriter.outputFileFor(it, null) }
      ?: OpStreamManifestWriter.outputFileFor(null, outputDirectory)

  /**
   * The [ManifestStamp]: one `path -> sha256` row per readable source file. A stamp with no rows is
   * [OpStreamManifestWriter.STAMP_STATUS_NO_SOURCES], since it proves nothing.
   */
  private fun buildStamp(
    moduleFragment: IrModuleFragment,
    sourceTextByFile: MutableMap<String, SourceFile?>,
    containedFailures: Int,
  ): ManifestStamp {
    val sources = ArrayList<ManifestStampSource>()
    val seen = HashSet<String>()
    for (file in moduleFragment.files) {
      val path = runCatching { file.fileEntry.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
      if (!seen.add(path)) continue
      val source = sourceFile(path, sourceTextByFile) ?: continue
      sources += ManifestStampSource(path = path, fp = source.fp)
    }
    val status = when {
      containedFailures > 0 -> OpStreamManifestWriter.STAMP_STATUS_PARTIAL_WALK
      sources.isEmpty() -> OpStreamManifestWriter.STAMP_STATUS_NO_SOURCES
      else -> OpStreamManifestWriter.STAMP_STATUS_OK
    }
    val module = runCatching { moduleFragment.name.asString() }.getOrNull().orEmpty()
    return ManifestStamp(module = module, status = status, sources = sources)
  }

  /**
   * Deletes [outputFile] after a failed walk or write and reports it. An absent manifest sends the reload task down the
   * full path; if the delete fails, the stamp still marks the file as not from this build.
   */
  private fun discardStaleManifest(pluginContext: IrPluginContext, outputFile: File, cause: Throwable) {
    val existed = runCatching { outputFile.isFile }.getOrDefault(false)
    val deleted = existed && runCatching { outputFile.delete() }.getOrDefault(false)
    report(
      pluginContext,
      CompilerMessageSeverity.STRONG_WARNING,
      "[HotSwan v2] the op-stream manifest could not be produced for this compile " +
        "(${cause::class.simpleName}: ${cause.message}). " +
        when {
          !existed -> "No stale file was left behind."
          deleted ->
            "The previous build's ${outputFile.name} was DELETED so it cannot be mistaken for " +
              "this build's — instant (iOS) reload will fall back to the full reload."
          else ->
            "The previous build's ${outputFile.absolutePath} could NOT be deleted; instant (iOS) " +
              "reload will refuse it via its build stamp and fall back to the full reload."
        } + " This is a HotSwan gap, not something to fix in your code.",
    )
  }

  /** [MessageCollector] report that never throws: a diagnostic must never fail a compile. */
  private fun report(
    pluginContext: IrPluginContext,
    severity: CompilerMessageSeverity,
    message: String,
  ) {
    runCatching { messageCollector.report(severity, message) }
  }

  /**
   * Writes `op-stream-producer-exclusions.json` and reports one aggregate message (a `WARNING` when no composable is
   * covered, `INFO` otherwise) through the message collector, since the Kotlin daemon swallows plugin stdout. Never
   * fails the build.
   */
  private fun reportExclusions(
    moduleFragment: IrModuleFragment,
    pluginContext: IrPluginContext,
    exclusions: List<ProducerExclusionRecord>,
    subjectCount: Int,
    coveredCount: Int,
  ) {
    // Written even with no subjects, so a previous build's sidecar cannot outlive its composables.
    val outFile = runCatching {
      // Must be a `src`-rooted file: KMP modules often lead with generated sources, and Kotlin/Native has no outputDirectory.
      val sourcePath = exclusions.firstNotNullOfOrNull { it.sourceFile }
        ?.takeIf { ProducerExclusionsWriter.canAnchorModuleBuildDir(it) }
        ?: moduleFragment.files.firstOrNull {
          ProducerExclusionsWriter.canAnchorModuleBuildDir(runCatching { it.fileEntry.name }.getOrNull())
        }?.fileEntry?.name
        ?: moduleFragment.files.firstOrNull()?.fileEntry?.name
      (sidecarBuildDir?.let { File(it, ProducerExclusionsWriter.RELATIVE_PATH) } ?: ProducerExclusionsWriter.outputFileFor(sourcePath, outputDirectory))?.let { f ->
        ProducerExclusionsWriter.writeExclusions(f, exclusions, subjectCount, coveredCount)
      }
    }.getOrNull()

    val histogram = exclusions.groupingBy { it.reasonCode.code }.eachCount()
      .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
      .joinToString(", ") { "${it.key}=${it.value}" }
    val unclassified = exclusions.count { it.reasonCode == ProducerSkipReasonCode.UNCLASSIFIED }
    // A module without composables writes the file but stays silent.
    if (subjectCount == 0) return
    val severity =
      if (coveredCount == 0) {
        CompilerMessageSeverity.WARNING
      } else {
        CompilerMessageSeverity.INFO
      }
    runCatching {
      messageCollector.report(
        severity,
        "[HotSwan v2] op-stream coverage: $coveredCount/$subjectCount @Composable(s) covered; " +
          "${exclusions.size} uncovered" +
          (if (histogram.isEmpty()) "" else " [$histogram]") +
          (outFile?.let { " — per-composable reasons: ${it.absolutePath}" } ?: ""),
      )
    }
    // UNCLASSIFIED is a gap in the taxonomy, a HotSwan defect, so it is reported outside the sidecar too.
    if (unclassified > 0) {
      runCatching {
        messageCollector.report(
          CompilerMessageSeverity.STRONG_WARNING,
          "[HotSwan v2] $unclassified @Composable(s) bailed with an UNCLASSIFIED reason — the op-stream " +
            "producer's reason taxonomy does not model that bail shape. This is a HotSwan gap, not " +
            "something to fix in your code; the sidecar names the IR node" +
            (outFile?.let { " (${it.absolutePath})" } ?: "") + ".",
        )
      }
    }
  }

  /**
   * SHA-256 of [decl]'s source span, the fingerprint of an uncovered declaration. Never a false "unchanged": an unreadable
   * file or out-of-range offsets fall back to a tagged hash of the IR dump.
   */
  private fun sourceSpanFingerprint(
    decl: IrDeclaration,
    filePath: String?,
    sourceTextByFile: MutableMap<String, SourceFile?>,
  ): String {
    val text = filePath?.let { sourceFile(it, sourceTextByFile) }?.text
    if (text == null) return OpStreamManifestWriter.sha256Hex("unknown:${safeDump(decl)}")
    val start = decl.startOffset
    val end = decl.endOffset
    return if (start in 0..end && end <= text.length) {
      OpStreamManifestWriter.sha256Hex(text.substring(start, end))
    } else {
      OpStreamManifestWriter.sha256Hex("dump:${safeDump(decl)}")
    }
  }

  /**
   * [decl]'s signature span, `sourceText[startOffset, body.startOffset)`: everything before the body, including default
   * expressions, which the op-stream does not carry. The body is excluded so formatting edits inside it change nothing.
   * Without readable source, falls back to a tagged dump of the value parameters (defaults included).
   */
  private fun signatureSpan(
    decl: IrSimpleFunction,
    filePath: String?,
    sourceTextByFile: MutableMap<String, SourceFile?>,
  ): String {
    val text = filePath?.let { sourceFile(it, sourceTextByFile) }?.text
    val start = decl.startOffset
    val end = runCatching { decl.body?.startOffset }.getOrNull() ?: UNDEFINED_OFFSET
    if (text == null || start < 0 || end < start || end > text.length) {
      val params = runCatching {
        decl.parameters.joinToString("\n") { safeDump(it) }
      }.getOrElse { "" }
      return "unknown-signature:$params"
    }
    return text.substring(start, end)
  }

  /** The source file at [path], read at most once per compile; null when unreadable. */
  private fun sourceFile(path: String, cache: MutableMap<String, SourceFile?>): SourceFile? =
    cache.getOrPut(path) {
      runCatching { File(path).readBytes() }.getOrNull()?.let(::SourceFile)
    }

  /** One source file: raw [bytes] for the stamp, decoded [text] for IR offsets, and their [fp]. */
  private class SourceFile(private val bytes: ByteArray) {
    /** UTF-8 decode, matching `File.readText()` and what IR offsets index. */
    val text: String by lazy(LazyThreadSafetyMode.NONE) { String(bytes, Charsets.UTF_8) }

    /** SHA-256 (hex) of the raw bytes: the build stamp's per-file value. */
    val fp: String by lazy(LazyThreadSafetyMode.NONE) { OpStreamManifestWriter.sha256Hex(bytes) }
  }

  /** `@HotSwanGroupKeys(anchors)`: the IntArray argument is a vararg of int constants, as an annotation array is in IR. */
  private fun groupKeysAnnotation(ctor: IrConstructor, anchors: IntArray, pluginContext: IrPluginContext): IrAnnotation {
    val intType = pluginContext.irBuiltIns.intType
    return IrAnnotationCompat.buildAnnotation(type = ctor.returnType, constructorSymbol = ctor.symbol).also { annotation ->
      annotation.arguments[0] = IrVarargImpl(
        SYNTHETIC_OFFSET, SYNTHETIC_OFFSET,
        type = ctor.parameters.single().type,
        varargElementType = intType,
      ).apply { anchors.forEach { elements += IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, intType, it) } }
    }
  }

  /** [dump] that never throws: the structural rendering used when a raw source span is unavailable. */
  private fun safeDump(decl: IrDeclaration): String =
    runCatching { decl.dump() }.getOrElse { decl.toString() }
}

/**
 * Whether [cls] is a named, non-local class, the only shape whose members get an unambiguous funKey. Must agree with
 * `ReloadableAdapterInjector.addressableReceiverClassOf` (same tests, same order): admitting what the adapter refuses
 * would publish a stream under a key no `blockFor` site consults. The hop cap turns a cyclic parent chain into a
 * refusal rather than a hang.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun isAddressableSubjectClass(cls: IrClass): Boolean {
  if (cls.name.isSpecial || cls.fqNameWhenAvailable == null) return false
  var parent: IrDeclarationParent? = runCatching { cls.parent }.getOrNull()
  var hops = 0
  while (parent != null) {
    if (parent is IrFunction) return false // declared inside a function => name not unique in the file
    if (hops++ >= MAX_SUBJECT_CLASS_PARENT_HOPS) return false
    parent = (parent as? IrDeclaration)?.let { runCatching { it.parent }.getOrNull() }
  }
  return true
}

/** [isAddressableSubjectClass]'s cycle guard; matches `ReloadableAdapterInjector.MAX_RECEIVER_PARENT_HOPS`. */
private const val MAX_SUBJECT_CLASS_PARENT_HOPS: Int = 64

/** Cycle guard for `ManifestWalk.visitMembers`; subjects below the cap stay in the class residue. */
internal const val MAX_NESTED_CLASS_DEPTH: Int = 32

/** The runtime's `HotSwanGroupKeys`, which the compiler plugin consumes and removes. */
private val GROUP_KEYS_CLASS_ID: ClassId =
  ClassId(FqName("com.skydoves.compose.hotswan.reload"), Name.identifier("HotSwanGroupKeys"))

/**
 * Whether the compiled body may share keys with the interpreted one. An unreadable flag is assumed on (Compose's
 * default); `ComposeStrongSkippingCeilingTest` reads the real catalog and ceiling Compose, so a reading that breaks
 * on a Compose upgrade shows there.
 */
internal fun sharesKeys(strongSkipping: Boolean?): Boolean = strongSkipping != false

/**
 * The strong-skipping message for a module with composables, or null when it is on or the memo model is off.
 * [keysReachCompiled] means the runtime has `HotSwanGroupKeys`. A warning only when requested group keys were lost.
 */
internal fun strongSkippingNote(
  strongSkipping: Boolean?,
  unreadable: String?,
  memo: OpStreamProducer.MemoModel?,
  groupKeys: Boolean,
  inlineWrap: Boolean,
  keysReachCompiled: Boolean,
): Pair<CompilerMessageSeverity, String>? {
  if (strongSkipping == true || memo == null) return null
  if (strongSkipping == null) {
    return CompilerMessageSeverity.INFO to
      "[HotSwan v2] could not read whether strong skipping is on in this module (${unreadable ?: "no cause recorded"}); " +
      "assumed on, Compose's default. If the module turns it off, a first reload can read a body's slots off and crash."
  }
  val armed = memo.arm && keysReachCompiled
  val lost = listOfNotNull(
    "inside inline contents (`Column {}`)".takeIf { inlineWrap && armed },
    "under arms, loops and contents (the group keys asked for are off)".takeIf { groupKeys && armed },
  )
  return (if (groupKeys && armed) CompilerMessageSeverity.WARNING else CompilerMessageSeverity.INFO) to
    "[HotSwan v2] strong skipping is off in this module, so Compose memoizes a lambda only when every capture is " +
    "stable, which the op-stream model does not infer. A body that memoizes a capturing lambda in a group its compiled " +
    "body shares (its own, or a content without a wrapper of ours) is left to the compiled reload" +
    (
      if (lost.isEmpty()) {
        "."
      } else {
        "; no other key is shared with the compiled body, so a reload re-creates the state ${lost.joinToString(" and ")} " +
          "on the first switch and on the revert."
      }
      ) +
    " Strong skipping on (Compose's default) restores both."
}
