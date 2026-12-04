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

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.DescriptorVisibility
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irSet
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithName
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithVisibility
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrReturnTarget
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrDeclarationReference
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrMemberAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrReturnTargetSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrVariableSymbolImpl
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * The extracted lowered baseline of one adapted `@Composable` ([ReloadableAdapterInjector]'s
 * output), the only body shape a reload delta may ship.
 *
 * [lambdaFn] is the `(a1..aN: Any?, c: Composer, changed: Int[, changed1: Int]) -> Any?` lambda
 * built after the Compose lowering, so it has no source-position group key that would move between
 * edits and re-key the reloaded body's slots. The adapter's guard (3) proves it self-contained,
 * which is what makes a deep copy under another parent valid.
 *
 * A Unit composable's baseline is invoked through `HotSwanBlocks.blockFor`, a value composable's
 * ([valuePath]) directly by `HotSwanBlocks.consultValue`, which only casts up to
 * [DeltaInstallEntryInjector.MAX_CONSULT_PARAMS] parameters;
 * [DeltaInstallEntryInjector.admissionRefusalOf] refuses value baselines above that.
 */
internal class AdaptedBaseline(
  val fn: IrSimpleFunction,
  /** `"<fqName>(<paramTypeFqNames>)"`: the collision-free subject key named on the wire. */
  val subjectKey: String,
  /** `subjectKey.hashCode()`: the registry and group key both sides derive independently. */
  val funKey: Int,
  /** Source value-parameter count (0..18); selects the `ComposableLambda.invoke` overload shape. */
  val valueParamCount: Int,
  /** True iff the resolved invoke overload carries a second `changed1` mask (arity 10..18). */
  val twoChanged: Boolean,
  /** The extracted lowered lambda itself, parented to [fn]. */
  val lambdaFn: IrSimpleFunction,
  /** Its exact `FunctionN` type, `(Any?×N, Composer, Int[, Int]) -> Any?`. */
  val lambdaType: IrType,
  /**
   * True iff this baseline belongs to a value composable, adapted through the `consultValue`
   * prologue rather than the Unit shell. It decides only the arity ceiling the admission check
   * applies, and it records the adapter's choice: a Unit-shell baseline also declares `Any?` as its
   * lambda return, so the type cannot tell them apart.
   */
  val valuePath: Boolean = false,
)

/**
 * Fills the body of the FIR-declared
 * `com.skydoves.compose.hotswan.reload.delta.hotswanInstallDeltaV1()`
 * ([FirDeltaEntryGenerationExtension]) with one statement per carried declaration
 *
 * ```
 * if (HotSwanBlocks.installNative(<funKey>, <lowered body>, <valueParamCount>, gated = true)) n = n + 1
 * ```
 *
 * and `return n`. The runtime `dlopen`s the delta, `dlsym`s the entry and calls it on the
 * composition thread; `HotSwanNativeDelta.load` treats a count of zero as a refusal, so the count
 * must be accurate.
 *
 * The funKey ([composableFunKey]) is a pure function of the declaration, so the delta derives the
 * same key the base image baked. The body is a deep copy of the adapter's extracted baseline lambda
 * (see [AdaptedBaseline]): it runs in the shell's stable `startRestartGroup(funKey)`, so in-body
 * `remember` slots survive, and it is evaluated once at load, so `blockFor` returns one stable
 * instance.
 *
 * ## Which declarations
 *
 * Exactly the subject keys in the `deltaInstallDecls` option, in order. The compiler cannot compute
 * them: the driver (`HotReloadIosTask.fastReloadGate`) diffs the manifest against the device's
 * baseline and passes the changed declarations the op-stream does not deliver, minus those whose
 * `sigFp` moved or that are new (they have no `blockFor` site in the running image; installing
 * would do nothing). Installing untouched composables would needlessly recompose and shadow them
 * for the process's life.
 *
 * ## Refusals
 *
 * A requested declaration is carried only if the adapter adapted it in this compile, its arity band
 * matches the runtime's (and [MAX_CONSULT_PARAMS] for value baselines; see [admissionRefusalOf]),
 * and the lambda survives re-parenting (no escaping value or `return`). Every refusal is a
 * `STRONG_WARNING` naming the declaration, and any refusal empties the whole entry: the host
 * records the request, not what the image carries, so a partial image would pass its coverage check
 * while rendering stale. An empty entry references no `installNative`, so
 * `IosDynamicCacheDriver.requireEntryExport` refuses it before anything is pushed.
 *
 * Off unless `deltaInstallDecls` is passed (only delta builds do); at runtime `installNative` also
 * requires `HOTSWAN_NATIVE_BLOCKS=1`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class DeltaInstallEntryInjector(
  private val pluginContext: IrPluginContext,
  /** The compile's diagnostics, from the registrar's configuration. */
  private val messageCollector: MessageCollector,
  /** The subject keys the driver asked this delta to carry, in the order they are to be installed. */
  private val requestedSubjectKeys: List<String>,
  /**
   * The declarations the running app does not have, unmangled, as the host measured them against
   * the device's baseline. A delta references the promoted file-locals its copied bodies name and
   * assumes the installed image exports them; one added by this edit cannot be there, and the image
   * would fail to `dlopen` ("symbol not found in flat namespace"). Naming them here lets the
   * carrier hold their value in the entry instead, as it does for a hoisted lambda.
   *
   * Empty on every reload the host has not measured.
   */
  private val absentDeclKeys: Set<String> = emptySet(),
  /**
   * Every subject key this module's adapter recorded into `op-stream-adapter-subjects.json` (the
   * host's adapter-eligibility set, including value composables this pass has no baseline for).
   * Read only to tell "adapted by the value path" from "not in this module" in a refusal message;
   * when empty the message uses the generic wording.
   */
  private val adaptedSubjectKeys: Set<String> = emptySet(),
  /**
   * Subject key to why the value adapter could not extract a baseline for it
   * ([ReloadableAdapterInjector.valueBaselineRefusals]). Usually empty; a key here reaches
   * [notAdaptedReason]'s value arm, which then names the offending reference instead of a category.
   */
  private val valueBaselineRefusals: Map<String, String> = emptyMap(),
  /** Kill switch for dropping the literal-overlay keys of what the entry installs. */
  private val literalOverlayDrop: Boolean = true,
) {

  /** `com.skydoves.compose.hotswan.reload.HotSwanBlocks`, else null (the pass does nothing). */
  private val hotSwanBlocksObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_BLOCKS_CLASS_ID)

  /** `HotSwanBlocks.installNative(key, block, valueParamCount, gated)`, else null (older runtime). */
  private val installNativeFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(INSTALL_NATIVE_CALLABLE_ID).firstOrNull()

  /** The literal overlay's owner, `Interpreter`, else null. */
  private val interpreterObject: IrClassSymbol? = pluginContext.referenceClass(INTERPRETER_CLASS_ID)

  /**
   * `Interpreter.dropLiteralOverlayKeys(keys)`, else null: an older runtime, whose delta leaves the
   * overlay alone. The compiler plugin and the iOS runtime are requested at one version, so null
   * means a skewed classpath, not a supported pairing.
   */
  private val dropLiteralOverlayKeysFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(DROP_LITERAL_OVERLAY_KEYS_CALLABLE_ID).firstOrNull()

  /**
   * Fills the delta entry. Returns the number of `installNative` calls emitted.
   *
   * The entry's body is assigned on every path that finds the declaration, failure paths included:
   * a plugin-generated function reaching codegen with no body crashes the backend, while "the delta
   * refuses at load" is the designed failure.
   */
  fun inject(
    moduleFragment: IrModuleFragment,
    adapted: List<AdaptedBaseline>,
    declined: List<AdapterExclusionRecord> = emptyList(),
  ): Int {
    if (requestedSubjectKeys.isEmpty()) return 0
    val refused = mutableListOf<Pair<String, String>>()
    val entry = findEntry(moduleFragment) ?: run {
      report(
        "the reload-delta option named ${requestedSubjectKeys.size} declaration(s) but this module " +
          "declares none of them, so no `${FirDeltaEntryGenerationExtension.ENTRY_FQ_NAME}` entry was " +
          "generated: ${requestedSubjectKeys.joinToString(", ")}. A delta built from this module would " +
          "carry no install entry and be refused at load.",
      )
      return 0
    }
    val blocks = hotSwanBlocksObject
    val installNative = installNativeFn
    if (blocks == null || installNative == null) {
      entry.body = emptyEntryBody(entry)
      report(
        "`HotSwanBlocks.installNative` is absent from this module's classpath (older " +
          "`interpreter-runtime-compose`), so `${FirDeltaEntryGenerationExtension.ENTRY_FN_NAME}` was " +
          "emitted returning 0 and the delta will be refused at load. Update the HotSwan iOS runtime.",
      )
      return 0
    }
    // groupBy, not associateBy: two adapted composables can share a subject key (`bareTpTokenOrFq`
    // collapses an unresolvable type parameter to `"?"`, and an `expect`/`actual` pair in one
    // compile collides too). associateBy would keep the last and install one composable's body
    // under a funKey both answer to, a wrong body at a right key, so an ambiguous key is refused
    // instead.
    val bySubjectKey = adapted.groupBy { it.subjectKey }
    // ── File-local references ──
    // All or nothing, and not an error: dropping only the blocked key would ship an image the host
    // believes complete, and an error would fail the app module's own compile, where this pass
    // runs. The empty entry is visible on the artifact (`IosDynamicCacheDriver.requireEntryExport`
    // refuses it). Every blocked key is reported.
    val fileLocalBlocked = requestedSubjectKeys.mapNotNull { key ->
      val baseline = bySubjectKey[key]?.singleOrNull() ?: return@mapNotNull null
      // The probe, not the baseline: the delta also carries the bodies of the hoisted `@Composable`
      // lambdas this declaration reads ([HoistedLambdaCarrier]), so what they reference must link
      // too.
      fileLocalReferenceOf(hoistInlinedProbeOf(baseline))?.let { key to it }
    }
    if (fileLocalBlocked.isNotEmpty()) {
      entry.body = emptyEntryBody(entry)
      for ((key, reason) in fileLocalBlocked) {
        report(
          "reload delta cannot carry `$key` — $reason A delta is compiled as a SEPARATE image, and " +
            "Kotlin gives a file-local declaration a signature only its own file can resolve, so the copy " +
            "would either fail the delta build or link to a stub that throws when the body first runs. " +
            "Give it `internal` visibility (module-wide, and the delta entry is in the same module) or " +
            "move the use behind an `internal`/`public` declaration. This delta's entry is emitted " +
            "installing NOTHING" + othersRefusedWith(requestedSubjectKeys.size) +
            ", so the reload falls back to the full leg, which applies every change.",
        )
      }
      // The same count the other refusal path reports, so the log reads the same whichever check
      // refused.
      reportSummary(carried = 0, refused = fileLocalBlocked.size)
      return 0
    }
    val carried = requestedSubjectKeys.mapNotNull { key ->
      val matches = bySubjectKey[key].orEmpty()
      when {
        matches.isEmpty() -> {
          refused += key to notAdaptedReason(key, adapted, declined)
          null
        }
        matches.size > 1 -> {
          refused += key to "${matches.size} adapted composables in this module share that subject key " +
            "(${matches.joinToString { it.fn.fqNameWhenAvailable?.asString() ?: it.subjectKey }}), so " +
            "installing it would put ONE body under a funKey both answer to. Disambiguate their value-" +
            "parameter types."
          null
        }
        else -> matches.single().let { baseline ->
          admissionRefusalOf(baseline)?.let { reason ->
            refused += key to reason
            null
          } ?: baseline
        }
      }
    }
    // ── One refusal policy: all or nothing ──
    // The host records the request, not what the image carries, so a delta missing one requested
    // key would pass its coverage check and render that declaration stale. Refusing costs one full
    // reload. The case the host cannot catch itself is a value composable listed as adapted but
    // without an installable baseline.
    if (refused.isNotEmpty()) {
      entry.body = emptyEntryBody(entry)
      for ((key, reason) in refused) {
        report(
          "reload delta cannot carry `$key` — $reason This delta's entry is emitted installing NOTHING" +
            othersRefusedWith(requestedSubjectKeys.size) +
            ", so the reload falls back to the full leg, which applies every change.",
        )
      }
      reportSummary(carried = 0, refused = refused.size)
      return 0
    }
    entry.body = if (carried.isEmpty()) emptyEntryBody(entry) else entryBody(entry, carried, blocks, installNative)
    reportSummary(carried = carried.size, refused = 0)
    return carried.size
  }

  /**
   * Reports how many of the requested declarations this image actually installs.
   *
   * Through the MessageCollector, not `System.out`: the Kotlin daemon swallows a compiler plugin's
   * stdout. `STRONG_WARNING` whenever anything was refused, so a delta that will be refused at load
   * is visible at default verbosity.
   */
  private fun reportSummary(carried: Int, refused: Int) {
    val summary = "reload delta install entry: $carried/${requestedSubjectKeys.size} declaration(s) " +
      "carried" + if (refused == 0) "" else " ($refused refused, see above)"
    runCatching {
      messageCollector.report(
        if (refused == 0) CompilerMessageSeverity.INFO else CompilerMessageSeverity.STRONG_WARNING,
        "[HotSwan v2] $summary",
      )
    }
  }

  /**
   * The FIR-generated entry, by FQN. Only top-level declarations are searched: the entry lives in
   * its own generated file in [FirDeltaEntryGenerationExtension.DELTA_PKG].
   */
  private fun findEntry(moduleFragment: IrModuleFragment): IrSimpleFunction? =
    moduleFragment.files.asSequence()
      .flatMap { it.declarations.asSequence() }
      .filterIsInstance<IrSimpleFunction>()
      .firstOrNull { it.fqNameWhenAvailable?.asString() == FirDeltaEntryGenerationExtension.ENTRY_FQ_NAME }

  /**
   * Why a requested declaration is not in [adapted].
   *
   * Quotes the adapter's own decline reason when there is one, so the user learns what to do
   * without opening a sidecar. The fallbacks cover a wrong overload (the key differs only in its
   * parameter signature) and a declaration this module does not contain.
   */
  private fun notAdaptedReason(
    subjectKey: String,
    adapted: List<AdaptedBaseline>,
    declined: List<AdapterExclusionRecord>,
  ): String {
    declined.firstOrNull { it.key == subjectKey }?.let {
      return "the reloadable adapter DECLINED it (${it.reasonCode.code}), so the running image has no " +
        "`HotSwanBlocks.blockFor` site to install into: ${it.detail}"
    }
    // Adapted by the value path, but its baseline extraction did not complete. Name that mechanism:
    // saying the adapter did not adapt it would be false and send the developer looking for a
    // decline that is in no sidecar. This is the one refusal class the host's adapter-eligibility
    // gate cannot see, because `op-stream-adapter-subjects.json` lists the subject as
    // socket-reloadable.
    if (subjectKey in adaptedSubjectKeys) {
      val why = valueBaselineRefusals[subjectKey]
      return if (why != null) {
        "the reloadable adapter adapted it as a VALUE composable (a `consultValue` prologue, not the Unit " +
          "shell) but could not extract a baseline body a delta image could carry: $why"
      } else {
        "the reloadable adapter adapted it as a VALUE composable (a `consultValue` prologue, not the Unit " +
          "shell) and this compile recorded no baseline lambda for it, so there is nothing for a delta " +
          "image to install. That is expected only when the value adapter itself was off for this compile."
      }
    }
    val bareFqName = FirDeltaEntryGenerationExtension.bareFqNameOf(subjectKey)
    val sameName = adapted.count { FirDeltaEntryGenerationExtension.bareFqNameOf(it.subjectKey) == bareFqName }
    return if (sameName > 0) {
      "this module adapts $sameName overload(s) of `$bareFqName` but none with this exact value-parameter " +
        "signature. The subject key must be byte-identical to the one in `op-stream-adapter-subjects.json`."
    } else {
      "the reloadable adapter did not adapt it in this compile, so the running image has no " +
        "`HotSwanBlocks.blockFor` site to install into and there is no extracted body to install."
    }
  }

  /** Null when [baseline] may be carried; otherwise the reason it may not be. */
  private fun admissionRefusalOf(baseline: AdaptedBaseline): String? {
    if (baseline.valueParamCount !in 0..MAX_VALUE_PARAMS) {
      return "it takes ${baseline.valueParamCount} value parameter(s); `HotSwanNativeBlocks" +
        ".containedNativeBlock` stops at $MAX_VALUE_PARAMS (the native `ComposableLambda` ceiling)."
    }
    // ── Value band ──
    // `consultValue` only casts up to 6 parameters and returns null above, so such a body would
    // install and never run. Unreachable today (`tryTransformValue` declines above 6) and kept
    // because that bound lives in another pass.
    if (baseline.valuePath && baseline.valueParamCount !in 0..MAX_CONSULT_PARAMS) {
      return "it is a VALUE composable taking ${baseline.valueParamCount} value parameter(s), and " +
        "`HotSwanBlocks.consultValue` — the ONLY reader of an installed value body — casts arities " +
        "0..$MAX_CONSULT_PARAMS and returns null above that. The delta would install successfully and " +
        "render nothing, which is worse than not shipping."
    }
    // The two arity-band derivations must agree. The adapter reads the `ComposableLambda.invoke`
    // overload it resolved; the runtime hard-codes `valueParamCount >= 10`. A mismatched
    // `changed`-word count is a ClassCastException at first invoke, the only pre-render check a
    // native body gets.
    val runtimeTwoChanged = baseline.valueParamCount >= FIRST_TWO_CHANGED_ARITY
    if (baseline.twoChanged != runtimeTwoChanged) {
      return "the resolved `ComposableLambda.invoke` overload carries " +
        "${if (baseline.twoChanged) "two" else "one"} `\$changed` mask for ${baseline.valueParamCount} " +
        "value parameter(s), but `HotSwanNativeBlocks.containedNativeBlock` presents " +
        "${if (runtimeTwoChanged) "two" else "one"} for that arity. The wrapper and the body would " +
        "disagree on the invoke shape, and the cast at invoke is the only pre-render check on a native body."
    }
    // Re-check self-containment on the final lambda tree. The adapter's guard (3) ran before the
    // body was assembled and ignores `return` targets; a `return` aimed at the enclosing composable
    // is fine while the lambda sits inside it and dangles once the copy lands under the delta
    // entry.
    escapingReferenceOf(hoistInlinedProbeOf(baseline))?.let { return it }
    // A hoisted `@Composable` lambda whose initializer cannot be resolved would leave the carried
    // body reading the base image's frozen instance: the install would succeed and an edit inside
    // that content slot would never render. Refuse by name; the reload then takes the full path.
    // See [HoistedLambdaCarrier].
    HoistedComposableLambdas.reachableFrom(baseline.lambdaFn)
      .firstOrNull { (property, initializer) ->
        // Only ours. A library's hoisted lambda arrives through inlining with no initializer, and
        // importing the base image's instance is correct for it. See
        // `HoistedComposableLambdas.isFromSource`.
        initializer == null && HoistedComposableLambdas.isFromSource(property)
      }
      ?.let { (property, _) ->
        return "its body reads the hoisted `@Composable` lambda " +
          "`${property.parent.let { (it as? IrDeclarationWithName)?.name ?: it }}." +
          "${property.name}`, whose initializer this compiler could not resolve, so the delta could only " +
          "carry a READ of the base image's frozen `ComposableLambdaImpl`. An edit made inside that " +
          "content slot would install successfully and never render."
      }
    return null
  }

  /**
   * A throwaway copy of [AdaptedBaseline.lambdaFn] with every hoisted `@Composable` lambda body
   * spliced in: the tree the two checks above must judge, because it is what the delta image
   * carries once [HoistedLambdaCarrier] has run.
   *
   * Spliced inline rather than hoisted to a local because these checks ask whether anything the
   * tree references is outside it; a local of the entry would look like an escape. The copy is
   * discarded.
   */
  private fun hoistInlinedProbeOf(baseline: AdaptedBaseline): IrSimpleFunction {
    val probe = baseline.lambdaFn.deepCopyWithSymbols(baseline.fn)
    probe.parent = baseline.fn
    spliceHoistedBodies(probe, depth = 0)
    return probe
  }

  private fun spliceHoistedBodies(root: IrElement, depth: Int) {
    if (depth > MAX_HOIST_DEPTH) return
    var spliced = false
    root.transformChildrenVoid(object : IrElementTransformerVoid() {
      override fun visitCall(expression: IrCall): IrExpression {
        val property = HoistedComposableLambdas.hoistedPropertyOf(expression)
          ?: return super.visitCall(expression)
        val initializer = HoistedComposableLambdas.initializerOf(property)
          ?: return super.visitCall(expression)
        spliced = true
        return initializer.deepCopyWithSymbols(null)
      }
    })
    if (spliced) spliceHoistedBodies(root, depth + 1)
  }

  /** `hotswanInstallDeltaV1() { return 0 }`, the fail-closed body the runtime refuses. */
  private fun emptyEntryBody(entry: IrSimpleFunction) =
    DeclarationIrBuilder(pluginContext, entry.symbol).irBlockBody {
      +irReturn(intConst(0))
    }

  private fun entryBody(
    entry: IrSimpleFunction,
    carried: List<AdaptedBaseline>,
    blocks: IrClassSymbol,
    installNative: IrSimpleFunctionSymbol,
  ): IrBody {
    // Built before the block below: building an install call discovers the hoisted `@Composable`
    // lambdas it needs and appends their locals to [carrier], and those locals must be emitted
    // before the first call that reads one.
    val carrier = HoistedLambdaCarrier(entry)
    val calls = carried.mapNotNull { installCall(entry, it, blocks, installNative, carrier) }
    // Read after every carry, so the hoisted-lambda locals and carried copies exist to be followed.
    val literalKeys = DeltaLiteralKeys(entry, carrier.locals)
    return DeclarationIrBuilder(pluginContext, entry.symbol).irBlockBody {
      // var n = 0
      val counter = IrVariableImpl(
        SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
        IrVariableSymbolImpl(), Name.identifier("hotswanInstalled"), pluginContext.irBuiltIns.intType,
        isVar = true, isConst = false, isLateinit = false,
      ).apply {
        initializer = intConst(0)
        parent = entry
      }
      +counter
      // The delta's own copies of every hoisted `@Composable` lambda the carried bodies read, in
      // dependency order (a nested one before the outer one that captures it). One `val` per holder
      // property, evaluated once when the runtime calls the entry; see [HoistedLambdaCarrier].
      for (local in carrier.locals) +local
      for (call in calls) {
        // if (HotSwanBlocks.installNative(key, <lowered body>, valueParamCount, gated = true)) n =
        // n + 1 ...and, once the body is installed,
        // `Interpreter.dropLiteralOverlayKeys("<keys it reads>")`: its defaults are the current
        // source's, and a patch made before this edit would shadow them. Inside the `if`: a body
        // the gate refused never ran, and the compiled one keeps its patch.
        val count = irSet(counter.symbol, increment(counter))
        val drop = dropCallOrNull(entry, literalKeys.readBy(call))
        +irIfThen(
          pluginContext.irBuiltIns.unitType,
          call,
          if (drop == null) {
            count
          } else {
            irBlock(resultType = pluginContext.irBuiltIns.unitType) {
              +drop
              +count
            }
          },
        )
      }
      +irReturn(counterGet(counter))
    }
  }

  /**
   * The literal-overlay keys a carried body reads, for the entry to drop once it has installed that
   * body. Every `Interpreter.literal*(key, default)` the wrap pass left in the body's tree,
   * followed into the code the body runs from the entry: the hoisted `@Composable` lambdas it reads
   * through the entry's locals, and the carried copies it calls. The Kotlin/Native counterpart of
   * the Android runtime's scan of a pushed class, and like it a match by string equality.
   */
  private inner class DeltaLiteralKeys(private val entry: IrSimpleFunction, locals: List<IrVariable>) {
    private val localBySymbol: Map<IrValueSymbol, IrVariable> = locals.associateBy { it.symbol }

    fun readBy(root: IrElement): Set<String> {
      val keys = LinkedHashSet<String>()
      val followed = HashSet<Any>()
      fun walk(element: IrElement) {
        element.acceptVoid(object : IrVisitorVoid() {
          override fun visitElement(element: IrElement) {
            element.acceptChildrenVoid(this)
          }

          override fun visitCall(expression: IrCall) {
            literalKeyOf(expression)?.let { keys += it }
            val callee = expression.symbol.owner
            // A carried copy lives beside the entry, in its file; what it runs, the installed body
            // runs.
            if (callee != entry && callee.parent == entry.parent && followed.add(callee)) callee.body?.let { walk(it) }
            super.visitCall(expression)
          }

          override fun visitGetValue(expression: IrGetValue) {
            val local = localBySymbol[expression.symbol]
            if (local != null && followed.add(local)) local.initializer?.let { walk(it) }
            super.visitGetValue(expression)
          }
        })
      }
      walk(root)
      return keys
    }
  }

  /**
   * The key of an `Interpreter.literal*` wrapper call: its first constant string argument, read by
   * visiting the call's direct children in argument order rather than through its argument list
   * (see [installCall] for why this plugin never reads that list back).
   */
  private fun literalKeyOf(call: IrCall): String? {
    val name = call.symbol.owner.fqNameWhenAvailable?.asString() ?: return null
    if (!name.startsWith(LITERAL_READER_PREFIX)) return null
    var key: String? = null
    call.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) = Unit

      override fun visitConst(expression: IrConst) {
        if (key == null) key = expression.value as? String
      }
    })
    return key
  }

  /**
   * `Interpreter.dropLiteralOverlayKeys("k1\nk2...")`, or null when there is nothing to drop, the
   * drop is switched off, or the runtime lacks the call.
   */
  private fun dropCallOrNull(entry: IrSimpleFunction, keys: Set<String>): IrExpression? {
    if (!literalOverlayDrop || keys.isEmpty()) return null
    val fn = dropLiteralOverlayKeysFn ?: return null
    val receiver = interpreterObject ?: return null
    val builder = DeclarationIrBuilder(pluginContext, entry.symbol)
    return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, fn).apply {
      for ((i, p) in fn.owner.parameters.withIndex()) {
        arguments[i] = if (p.kind == IrParameterKind.DispatchReceiver) {
          builder.irGetObject(receiver)
        } else {
          val joined = keys.joinToString("\n")
          IrConstImpl.string(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.stringType, joined)
        }
      }
    }
  }

  /**
   * The top-level property [expression] reads when the device does not have it, else null. Names
   * are already mangled by [DeltaFileLocalPromotion], so the `$hs$<hex>` infix is stripped before
   * matching the host's keys. Properties the device has resolve against the installed image.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun absentPropertyOf(expression: IrCall): IrProperty? {
    if (absentDeclKeys.isEmpty()) return null
    val property = expression.symbol.owner.correspondingPropertySymbol?.owner ?: return null
    if (property.parent !is IrPackageFragment) return null
    val fq = property.fqNameWhenAvailable?.asString() ?: return null
    val unmangled = fq.substringBefore(DeltaFileLocalPromotion.MANGLE_INFIX)
    return property.takeIf { unmangled in absentDeclKeys }
  }

  /**
   * The top-level function [expression] calls when the device does not have it, else null. Matched
   * by unmangled bare name, so all overloads of an absent name are carried, which is the safe
   * direction.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun absentFunctionOf(expression: IrCall): IrSimpleFunction? {
    if (absentDeclKeys.isEmpty()) return null
    val callee = expression.symbol.owner
    if (callee.correspondingPropertySymbol != null) return null
    if (callee.parent !is IrPackageFragment) return null
    val fq = callee.fqNameWhenAvailable?.asString() ?: return null
    val unmangled = fq.substringBefore(DeltaFileLocalPromotion.MANGLE_INFIX)
    return callee.takeIf { unmangled in absentDeclKeys }
  }

  /**
   * `expression` re-pointed at [target], with arguments and type arguments carried over by
   * position.
   *
   * Positional binding is exact here because [target] is a deep copy of the callee, so its
   * parameter list is the same list. `IrCall.symbol` is a `val`, so the call is rebuilt rather than
   * mutated.
   */
  private fun rebindCall(expression: IrCall, target: IrSimpleFunctionSymbol): IrExpression {
    val rebuilt = IrCallImpl.fromSymbolOwner(expression.startOffset, expression.endOffset, target)
    for (index in expression.typeArguments.indices) {
      if (index < rebuilt.typeArguments.size) rebuilt.typeArguments[index] = expression.typeArguments[index]
    }
    for (index in expression.arguments.indices) {
      if (index < rebuilt.arguments.size) rebuilt.arguments[index] = expression.arguments[index]
    }
    return rebuilt
  }

  /** Carried copies, shared across every carrier: a function is copied once however many bodies call it. */
  private val carriedFunctions = LinkedHashMap<IrSimpleFunction, IrSimpleFunction>()
  private val carriedInProgress = HashSet<IrSimpleFunction>()

  /**
   * The delta's own copies of the hoisted `@Composable` lambdas its carried bodies read. Compose
   * hoists a capture-free lambda's body into `ComposableSingletons$<File>Kt`
   * ([HoistedComposableLambdas]), so a carried body would otherwise read the base image's frozen
   * instance and an edit inside it would not render.
   *
   * For each holder property read, the entry declares
   * `val hotswanHoistedLambda_0 = composableLambdaInstance(<same durable key>, <tracked>) { ... }`,
   * a deep copy of Compose's initializer, and the carried body reads that local. The entry runs
   * once, so the instance is stable and skippable children still skip; keeping Compose's durable
   * key re-enters the same group, so `remember` state inside the lambda survives. The app image is
   * unchanged. An unresolvable holder is refused in [admissionRefusalOf].
   */
  private inner class HoistedLambdaCarrier(private val entry: IrSimpleFunction) {
    /** One `val` per holder property, in dependency order (a nested lambda's local comes first). */
    val locals: MutableList<IrVariable> = mutableListOf()

    private val byProperty = LinkedHashMap<IrProperty, IrVariable>()
    private val inProgress = HashSet<IrProperty>()

    /**
     * This entry file's own copy of [fn], created on first use: a top-level declaration under a
     * fresh name (two declarations with one signature would clash). Recurses through [carry], so
     * its own absent references are carried too; re-entry returns null on a cycle.
     */
    fun carriedFunctionFor(fn: IrSimpleFunction): IrSimpleFunction? {
      carriedFunctions[fn]?.let { return it }
      if (!carriedInProgress.add(fn)) return null
      try {
        val file = entry.parent as? IrFile ?: return null
        val copy = fn.deepCopyWithSymbols(file)
        copy.name = Name.identifier(
          fn.name.asString() + "\u0024hsCarried\u0024" + carriedFunctions.size,
        )
        copy.parent = file
        // Registered before the recursion, so a mutually recursive pair finds the half already
        // made.
        carriedFunctions[fn] = copy
        file.declarations += copy
        // Its own carrier, not this one: a held value becomes a local `val`, and this carrier's
        // locals are emitted into the entry's body, which a separate top-level copy cannot read
        // (the delta build would fail with "A use of uninitialized variable").
        val own = HoistedLambdaCarrier(copy)
        own.carry(copy)
        own.locals.reversed().forEach { local ->
          local.parent = copy
          (copy.body as? IrBlockBody)?.statements?.add(0, local)
        }
        stripSourceOffsets(copy)
        return copy
      } finally {
        carriedInProgress.remove(fn)
      }
    }

    /** Rewrites every hoisted-lambda read in [root] to a read of this entry's own copy. */
    fun carry(root: IrElement) {
      root.transformChildrenVoid(object : IrElementTransformerVoid() {
        override fun visitCall(expression: IrCall): IrExpression {
          val property = HoistedComposableLambdas.hoistedPropertyOf(expression)
            ?: absentPropertyOf(expression)
          if (property != null) {
            val local = localFor(property) ?: return super.visitCall(expression)
            return IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, local.type, local.symbol)
          }
          // A call to a function the device does not have. Its arguments are transformed first
          // (they may name absent declarations too), then the call is re-pointed at the copy.
          val absent = absentFunctionOf(expression)
          val transformed = super.visitCall(expression)
          if (absent == null || transformed !is IrCall) return transformed
          val copy = carriedFunctionFor(absent) ?: return transformed
          return rebindCall(transformed, copy.symbol)
        }
      })
    }

    /**
     * This entry's `val` holding [property]'s lambda, created on first use, or null when the
     * initializer could not be resolved (refused upstream) or the holder graph is cyclic
     * (impossible for a hoisted initializer, but guarded; either way the accessor read stays).
     */
    private fun localFor(property: IrProperty): IrVariable? {
      byProperty[property]?.let { return it }
      if (!inProgress.add(property)) return null
      try {
        val initializer = HoistedComposableLambdas.initializerOf(property)
          ?: property.backingField?.initializer?.expression
          ?: return null
        val type = property.backingField?.type ?: return null
        val copy = initializer.deepCopyWithSymbols(entry)
        // Recurse first: a lambda hoisted out of this one must be declared before the local reading
        // it.
        carry(copy)
        stripSourceOffsets(copy)
        val local = IrVariableImpl(
          SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
          IrVariableSymbolImpl(), Name.identifier("hotswanHoistedLambda_${byProperty.size}"), type,
          isVar = false, isConst = false, isLateinit = false,
        ).apply {
          this.initializer = copy
          parent = entry
        }
        byProperty[property] = local
        locals += local
        return local
      } finally {
        inProgress.remove(property)
      }
    }
  }

  /**
   * `HotSwanBlocks.installNative(<funKey>, <lowered body>, <valueParamCount>, gated = true)`, with
   * arguments bound by parameter name (positional binding would cross-wire against a reordered
   * runtime). `gated` is passed explicitly: the post-settle slot gate must never be turned off by a
   * delta. Returns null (a refusal) if a parameter stays unbound, rather than failing IR validation
   * in the delta build.
   */
  private fun installCall(
    entry: IrSimpleFunction,
    baseline: AdaptedBaseline,
    blocks: IrClassSymbol,
    installNative: IrSimpleFunctionSymbol,
    carrier: HoistedLambdaCarrier,
  ): IrExpression? {
    val builder = DeclarationIrBuilder(pluginContext, entry.symbol)
    // Bound slots are tracked as they are written rather than read back from `call.arguments`:
    // reading the argument list would add a `ValueArgumentsList.get` reference that resolves only
    // through `java.util.ArrayList`, and this plugin ships against two compiler versions (see
    // `Kotlin23xConsumerAbiTest`). Keep it write-only, like every other injector here.
    val bound = HashSet<Int>()
    val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, installNative).apply {
      for ((i, p) in installNative.owner.parameters.withIndex()) {
        when {
          p.kind == IrParameterKind.DispatchReceiver -> arguments[i] = builder.irGetObject(blocks)
          p.name.asString() == PARAM_KEY -> arguments[i] = intConst(baseline.funKey)
          p.name.asString() == PARAM_BLOCK -> arguments[i] = deltaBodyOf(entry, baseline, carrier)
          p.name.asString() == PARAM_VALUE_PARAM_COUNT -> arguments[i] = intConst(baseline.valueParamCount)
          p.name.asString() == PARAM_GATED -> arguments[i] = boolConst(true)
          else -> continue
        }
        bound += i
      }
    }
    val unbound = installNative.owner.parameters.filterIndexed { i, _ -> i !in bound }
    return if (unbound.isEmpty()) {
      call
    } else {
      null.also {
        report(
          "`HotSwanBlocks.installNative` on this classpath has parameter(s) this plugin does not know " +
            "how to bind (${unbound.joinToString { p -> p.name.asString() }}), so no delta call could be " +
            "emitted for funKey=${baseline.funKey}. The plugin and the HotSwan iOS runtime are skewed.",
        )
      }
    }
  }

  /**
   * The delta's body for one declaration: a deep copy of the adapter's extracted baseline lambda,
   * the same tree `blockFor` receives, re-parented under the entry. Sound because the adapter
   * proved it self-contained; [escapingReferenceOf] re-checks the final tree.
   */
  private fun deltaBodyOf(
    entry: IrSimpleFunction,
    baseline: AdaptedBaseline,
    carrier: HoistedLambdaCarrier,
  ): IrFunctionExpression {
    val copy = baseline.lambdaFn.deepCopyWithSymbols(entry)
    copy.parent = entry
    // Reads of Compose's hoisted `@Composable` lambda holders become reads of this entry's own
    // copies; otherwise an edit inside a content slot would install and never render. See
    // [HoistedLambdaCarrier].
    carrier.carry(copy)
    stripSourceOffsets(copy)
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = baseline.lambdaType,
      function = copy,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * Clears every source offset in the re-parented copy. The offsets index the original source file,
   * and the copy lands in the generated entry file, so codegen would crash emitting line numbers.
   * The cost is no line numbers in a delta body's stack traces;
   * `HotSwanNativeBlocks.containedNativeBlock` still logs the exception type.
   */
  private fun stripSourceOffsets(root: IrElement) {
    root.acceptVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        element.startOffset = SYNTHETIC_OFFSET
        element.endOffset = SYNTHETIC_OFFSET
        element.acceptChildrenVoid(this)
      }
    })
  }

  /**
   * A description of the first reference that would escape [lambdaFn] if re-parented, or null.
   * `deepCopyWithSymbols` only remaps symbols declared inside the copy, so every
   * `IrDeclarationReference` is checked: it escapes iff its declaration's parent chain reaches a
   * function outside the lambda. Values and `return`s get specific messages. Broader than the
   * adapter's guard (3), which only checks value reads and writes.
   */
  private fun escapingReferenceOf(lambdaFn: IrSimpleFunction): String? {
    val boundValues = HashSet<IrValueSymbol>()
    val boundTargets = HashSet<IrReturnTargetSymbol>()
    lambdaFn.acceptVoid(object : IrVisitorVoid() {
      // `IrReturnTarget` includes `IrReturnableBlock`, which an inliner or an earlier plugin can
      // leave in the body; collecting only functions would misreport a copyable body as having a
      // non-local return. Matching on the interfaces keeps this right when new kinds are added.
      override fun visitElement(element: IrElement) {
        if (element is IrReturnTarget) boundTargets += element.symbol
        if (element is IrValueDeclaration) boundValues += element.symbol
        element.acceptChildrenVoid(this)
      }
    })
    var escape: String? = null
    lambdaFn.acceptVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (escape == null && element is IrDeclarationReference) check(element)
        if (escape == null && element is IrReturn && element.returnTargetSymbol !in boundTargets) {
          escape = "its extracted body contains a non-local `return` out of the enclosing composable, " +
            "which has no meaning once the body is installed from a delta image."
        }
        element.acceptChildrenVoid(this)
      }

      /**
       * A referenced declaration is fine unless it is local to a function the copy will not be
       * inside. A top-level or member declaration's parent chain reaches an `IrFile` or `IrClass`
       * without passing through a function, while a local of the enclosing composable reaches that
       * composable, which is not in [boundTargets]. Values get their own wording ("reads `x`")
       * because they are the likeliest offender.
       */
      fun check(reference: IrDeclarationReference) {
        val owner = runCatching { reference.symbol.owner }.getOrNull() as? IrDeclaration ?: return
        if (owner is IrValueDeclaration && owner.symbol in boundValues) return
        var parent: IrDeclarationParent? = runCatching { owner.parent }.getOrNull()
        while (parent != null) {
          if (parent is IrFunction) {
            if (parent.symbol !in boundTargets) {
              val what = if (owner is IrValueDeclaration) "reads" else "references"
              escape = "its extracted body $what `${(owner as? IrDeclarationWithName)?.name ?: owner}`, " +
                "declared inside `${parent.name}` but OUTSIDE the extracted lambda; re-parenting the copy " +
                "into the delta entry would leave it dangling."
            }
            return
          }
          parent = (parent as? IrDeclaration)?.let { runCatching { it.parent }.getOrNull() } ?: return
        }
      }
    })
    return escape
  }

  /**
   * A description of the first declaration [lambdaFn] references that the delta image cannot link,
   * or null. Unlike [escapingReferenceOf] (lexical scope), this checks file scope: a top-level
   * `private` declaration gets a file-anchored signature, so `konanc` fails with "No file for", or,
   * for a same-file `private @Composable`, partial linkage silently replaces the call with
   * `throwIrLinkageError`.
   *
   * Same rule as `ComposableThunkInjector.rebuiltBodyIsLinkable`: a reference is fine iff declared
   * inside the copied tree or its whole parent chain is free of `private` / `private_to_this` /
   * `local` (so a public member of a private class is refused too). Types are checked as well.
   * Unlike that function, local classes in the body are allowed: a delta does not hoist them, so
   * their signatures stay valid.
   */
  private fun fileLocalReferenceOf(lambdaFn: IrSimpleFunction): String? {
    // Everything declared inside the copy travels with it, so a file-local signature on it is
    // harmless. Identity-keyed, as in `rebuiltBodyIsLinkable`'s `ownDeclarations`.
    val own = HashSet<IrDeclaration>().apply { add(lambdaFn) }
    lambdaFn.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrDeclaration) own.add(element)
        element.acceptChildrenVoid(this)
      }
    })

    /** The first link in [decl]'s parent chain that is file-local, or null when the chain is clean. */
    fun fileLocalLinkOf(decl: IrDeclaration?): IrDeclaration? {
      var node: IrDeclaration? = decl ?: return null
      var hops = 0
      while (node != null) {
        if (node in own) return null
        if (node is IrDeclarationWithVisibility && isFileLocalVisibility(node.visibility)) return node
        // A 64-hop chain is not a real declaration; treat the overrun as unlinkable.
        if (hops++ >= MAX_PARENT_HOPS) return decl
        node = runCatching { node?.parent }.getOrNull() as? IrDeclaration
      }
      // Reached the IrFile / IrPackageFragment: a module-wide symbol, which links.
      return null
    }

    var reason: String? = null
    fun refuse(referenced: IrDeclaration, blocking: IrDeclaration) {
      if (reason != null) return
      val what = (referenced as? IrDeclarationWithName)?.name?.asString() ?: referenced.toString()
      val visibility = (blocking as? IrDeclarationWithVisibility)?.visibility?.name ?: "file-local"
      reason = if (blocking === referenced) {
        "its extracted body references `$what`, which is `$visibility` in the file the composable is " +
          "written in."
      } else {
        val container = (blocking as? IrDeclarationWithName)?.name?.asString() ?: blocking.toString()
        "its extracted body references `$what`, which is reachable only through `$container` — " +
          "`$visibility`, and therefore file-local — in the file the composable is written in."
      }
    }
    fun checkDecl(decl: IrDeclaration?) {
      if (reason == null && decl != null) fileLocalLinkOf(decl)?.let { refuse(decl, it) }
    }
    fun checkType(type: IrType?) {
      if (reason != null || type == null) return
      // A type parameter belongs to an enclosing generic declaration and dangles after the move
      // unless its owner travels with the copy (as in `rebuiltBodyIsLinkable.checkType`).
      (type.classifierOrNull as? IrTypeParameterSymbol)?.let { tp ->
        val owner: IrDeclaration? = runCatching { tp.owner }.getOrNull()
        if (owner == null || !own.contains(owner)) {
          val name = (owner as? IrDeclarationWithName)?.name?.asString() ?: "?"
          reason = "its extracted body mentions the type parameter `$name`, which is declared outside " +
            "the body and cannot travel with the copy."
          return
        }
      }
      checkDecl(runCatching { type.classOrNull?.owner }.getOrNull())
      (type as? IrSimpleType)?.arguments?.forEach { checkType((it as? IrTypeProjection)?.type) }
    }

    lambdaFn.acceptVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (reason != null) return
        // One arm for every declaration-reference kind, for the reason given in
        // [escapingReferenceOf].
        if (element is IrDeclarationReference) {
          checkDecl(runCatching { element.symbol.owner }.getOrNull() as? IrDeclaration)
        }
        if (element is IrMemberAccessExpression<*>) element.typeArguments.forEach { checkType(it) }
        if (element is IrTypeOperatorCall) checkType(element.typeOperand)
        if (element is IrExpression) checkType(element.type)
        if (element is IrValueDeclaration) checkType(element.type)
        if (element is IrFunction) {
          checkType(element.returnType)
          element.parameters.forEach { checkType(it.type) }
        }
        element.acceptChildrenVoid(this)
      }
    })
    return reason
  }

  /**
   * ", including the N other declaration(s) named with it, because ...", or nothing when this delta
   * was asked to carry only one declaration.
   */
  private fun othersRefusedWith(requested: Int): String = if (requested <= 1) {
    ""
  } else {
    " — including the ${requested - 1} other declaration(s) named with it, because an image carrying " +
      "only some of them is indistinguishable from one carrying all of them once it is on the device"
  }

  /**
   * The visibilities that do not survive a move into another file of the same module: Kotlin
   * serializes such a declaration under a file-local `IdSignature` instead of a module-wide one.
   * The same set as [ComposableThunkInjector]'s `isFileLocalVisibility`; the two passes cannot see
   * each other, and `RealComposeDeltaInstallEntryTest` checks that they agree by reading both
   * sources.
   */
  private fun isFileLocalVisibility(visibility: DescriptorVisibility): Boolean =
    visibility == DescriptorVisibilities.PRIVATE ||
      visibility == DescriptorVisibilities.PRIVATE_TO_THIS ||
      visibility == DescriptorVisibilities.LOCAL

  private fun increment(counter: IrVariable): IrExpression {
    val plus = pluginContext.irBuiltIns.intPlusSymbol
    return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, plus).apply {
      for ((i, p) in plus.owner.parameters.withIndex()) {
        arguments[i] = if (p.kind == IrParameterKind.DispatchReceiver) counterGet(counter) else intConst(1)
      }
    }
  }

  private fun counterGet(counter: IrVariable): IrExpression =
    IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, counter.type, counter.symbol)

  private fun intConst(v: Int): IrExpression =
    IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.intType, v)

  private fun boolConst(v: Boolean): IrExpression =
    IrConstImpl.boolean(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.booleanType, v)

  /**
   * A refusal is a `STRONG_WARNING`, never an error. A delta build that dies takes the whole reload
   * with it, while a delta that carries less than asked is refused at load, the fail-closed outcome
   * the runtime is written for.
   */
  private fun report(message: String) {
    runCatching {
      messageCollector.report(CompilerMessageSeverity.STRONG_WARNING, "[HotSwan v2] $message")
    }
  }

  internal companion object {
    /** The `ComposableLambda`/`containedNativeBlock` value-parameter ceiling. */
    const val MAX_VALUE_PARAMS: Int = 18

    /**
     * `HotSwanBlocks.consultValue`'s cast band, the ceiling for value baselines. Above it the
     * compiled body runs although `installNative` reports success.
     * `RealComposeDeltaInstallEntryTest` pins it against `HotSwanBlocks.kt`.
     */
    const val MAX_CONSULT_PARAMS: Int = 6

    /** Parent-chain walk bound; a longer chain is not real and counts as unlinkable. */
    private const val MAX_PARENT_HOPS: Int = 64

    /**
     * Nesting bound for the hoisted-lambda splice (`Scaffold { TopAppBar { Text() } }` is three
     * levels in one holder). Mirrors `HoistedComposableLambdas.MAX_DEPTH`; an overrun leaves the
     * remaining reads unspliced, which the unresolvable-holder refusal then catches.
     */
    private const val MAX_HOIST_DEPTH: Int = 16

    /** First arity whose `ComposableLambda.invoke` carries a second `changed1` mask. */
    const val FIRST_TWO_CHANGED_ARITY: Int = 10

    private val RELOAD_PKG: FqName = FqName("com.skydoves.compose.hotswan.reload")

    private val HOTSWAN_BLOCKS_CLASS_ID: ClassId = ClassId(RELOAD_PKG, Name.identifier("HotSwanBlocks"))

    private val INSTALL_NATIVE_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanBlocks"),
      callableName = Name.identifier("installNative"),
    )

    private val INTERPRETER_PKG: FqName = FqName("com.skydoves.compose.hotswan.interpreter.runtime")

    private val INTERPRETER_CLASS_ID: ClassId = ClassId(INTERPRETER_PKG, Name.identifier("Interpreter"))

    /** Every literal reader the wrap pass emits is a member of `Interpreter` named `literal...`. */
    private const val LITERAL_READER_PREFIX: String = "com.skydoves.compose.hotswan.interpreter.runtime.Interpreter.literal"

    private val DROP_LITERAL_OVERLAY_KEYS_CALLABLE_ID: CallableId = CallableId(
      packageName = INTERPRETER_PKG,
      className = FqName("Interpreter"),
      callableName = Name.identifier("dropLiteralOverlayKeys"),
    )

    // `installNative`'s parameter names matter: arguments are bound by name, not position.
    private const val PARAM_KEY: String = "key"
    private const val PARAM_BLOCK: String = "block"
    private const val PARAM_VALUE_PARAM_COUNT: String = "valueParamCount"
    private const val PARAM_GATED: String = "gated"
  }
}
