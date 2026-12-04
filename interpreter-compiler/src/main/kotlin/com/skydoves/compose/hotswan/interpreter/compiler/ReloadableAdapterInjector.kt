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
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irEqualsNull
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irReturnUnit
import org.jetbrains.kotlin.ir.builders.irUnit
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetObjectValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrSetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrVariableSymbolImpl
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.types.isNullable
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.dump
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.parentClassOrNull
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.util.render
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.platform.jvm.isJvm
import java.io.File

/**
 * Rewrites `@Composable` functions into the registry-driven reloadable shape used by Kotlin/Native
 * Compose hot reload:
 *
 * ```
 * // Before (what Compose lowered):
 * $composer = $composer.startRestartGroup(K)
 * <inner lowered body>
 * $composer.endRestartGroup()?.updateScope { ... }
 *
 * // After:
 * $composer = $composer.startRestartGroup(K)                       // kept
 * var $dirty = $changed; if ($changed and ... == 0) $dirty = ...   // kept
 * composableLambda($composer, FOO_KEY, tracked = true,
 *     HotSwanBlocks.blockFor(FOO_KEY, baseline = { a1..aN, c, changed ->
 *         <inner lowered body, p_i -> a_i (cast), $composer -> c>
 *     }),
 * )(p1..pN, $composer, $dirty)
 * $composer.endRestartGroup()?.updateScope { ... }                 // kept
 * ```
 *
 * Only the skip `WHEN` is dropped. `$dirty` is passed to the block because every `Composer.cache`
 * inside it needs it for its invalidation predicate (see [BaselineRemapper]).
 *
 * `composableLambda` yields an identity-stable `ComposableLambdaImpl(FOO_KEY)` that swaps `_block`
 * only when `blockFor` returns a different instance. The compiled baseline is a stable singleton,
 * so nothing swaps until an op-stream is installed; then `invoke` opens the same
 * `startRestartGroup(FOO_KEY)`, the reloaded body's `remember`s re-enter the same slots, and state
 * is preserved.
 *
 * Runs after the Compose lowering (see [InterpreterIrGenerationExtension.generate]). The funKey is
 * [composableFunKey]. Up to 9 block parameters use the single-`changed` `ComposableLambda.invoke`
 * overloads, 10..18 the two-`changed` ones; above that the composable is declined. Value-returning
 * composables take [tryTransformValue]; receivers and defaults are handled in [tryTransform].
 *
 * Marker mode (default) targets `@Reloadable` composables only. Blanket mode ([blanket]) targets
 * every eligible `@Composable` except hand-written adapters ([bodyReferencesAdapterRuntime]) and
 * `@ComposableThunk` exit targets. Without the runtime symbols the pass does nothing.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class ReloadableAdapterInjector(
  private val pluginContext: IrPluginContext,
  /** The compile's diagnostics, from the registrar's configuration. */
  private val messageCollector: MessageCollector,
  /**
   * Blanket targeting. When `false` (default), only `@Reloadable` composables are rewritten. When
   * `true`, every eligible `@Composable` is rewritten without a marker, except composables that
   * already carry a hand-written adapter or are `@ComposableThunk` exit targets (see
   * [tryTransform]). Threaded from the Gradle plugin's `reloadAdapterBlanket` option.
   */
  private val blanket: Boolean = false,
  /**
   * kotlinc's class-output dir, the fallback anchor for the exclusion sidecar (see
   * [AdapterSubjectsManifestWriter.exclusionsOutputFileFor]). Null on Kotlin/Native and by default;
   * the primary anchor is a candidate composable's source path, present on every backend, so the
   * sidecar still lands next to `op-stream-adapter-subjects.json`.
   */
  private val outputDirectory: File? = null,
  /** Replaces the module's `build/` for the exclusions sidecar; `null` keeps the normal anchor. */
  private val sidecarBuildDir: File? = null,
  /**
   * Arms the one-shot memo re-init term inside every extracted baseline that memoises a lambda. Set
   * only with `promoteFileLocalRefs` (iOS simulator dynamic-cache builds), the one setup where a
   * reload delta is loaded; elsewhere the IR is unchanged.
   *
   * A delta install re-runs the funKey group over the same slots, so `Composer.cache` would return
   * the lambda the previous body built and an edit inside it would not render. The term,
   * `changed(<body salt>) or <predicate>`, uses a compile-time hash of the body: it is true on the
   * first composition after a different body arrives and false afterwards. Only caches returning a
   * lambda are armed; re-running a cached value or state would lose what the reload preserves.
   */
  private val memoReinitArm: Boolean = false,
  /**
   * With the arm, key every memoized lambda by each of its captures in first-use order, adding the
   * `changed` Compose elided for a capture it proved static (see
   * [BaselineRemapper.everyCaptureKeyed]). `false` is the kill switch, also used when the
   * op-streams pay no memoization slots.
   */
  private val memoEveryCapture: Boolean = true,
) {

  /**
   * The declined adapter candidates of the last [inject]: the exclusion report written to
   * `op-stream-adapter-exclusions.json` and summarized as one compiler message. Exposed for tests.
   */
  internal val exclusions: List<AdapterExclusionRecord> get() = declined

  private val declined = mutableListOf<AdapterExclusionRecord>()

  /**
   * The extracted baseline of every composable this pass adapted (Unit shell and value path), which
   * [DeltaInstallEntryInjector] re-parents into a delta entry and [DeltaFileLocalPromotion] scans.
   * Does not affect the emitted IR.
   */
  internal val adaptedBaselines: List<AdaptedBaseline> get() = baselines

  private val baselines = mutableListOf<AdaptedBaseline>()

  /**
   * Subject key to why [valueBaselineOf] could not lift a value composable's body, for composables
   * it did adapt through the `consultValue` prologue.
   *
   * That is not a decline: the composable is adapted, published as a subject and reloadable over
   * the socket; only a reload delta cannot carry it. Recording the reason lets
   * [DeltaInstallEntryInjector] name the offending reference.
   */
  internal val valueBaselineRefusals: Map<String, String> get() = valueBaselineMisses

  private val valueBaselineMisses = LinkedHashMap<String, String>()

  /** How many declarations [isAdapterCandidate] admitted (adapted + declined). Exposed for tests. */
  internal var candidateCount: Int = 0
    private set

  /**
   * `Composer.cache` sites the remapper walked in a carried body: the memo arm's denominator.
   * Counted where the arm is decided ([BaselineRemapper.visitCall]'s `cache` branch), so the counts
   * below cannot drift from the code.
   */
  internal var memoCacheSites: Int = 0
    private set

  /** Memo sites [BaselineRemapper.everyCaptureKeyed] completed, and the keys it added. */
  internal var memoKeyedSites: Int = 0
    private set
  internal var memoKeysAdded: Int = 0
    private set

  /**
   * Compose memo sites of a capturing lambda whose key list [BaselineRemapper.everyCaptureKeyed]
   * could not complete. The producer pays one slot per capture at each such site and the compiled
   * body may not match, so the report reports the count rather than letting "keyed" read as "all".
   */
  internal var memoKeyDeclines: Int = 0
    private set

  /**
   * One record per [memoKeyDeclines]: the site (its file and the memoized lambda's source span, or
   * the cache call's when no lambda was found), the enclosing body, and the refusing check.
   * [GroupKeyStabilizer] joins these with the groups whose keys the compiled body shares: such a
   * site inside one breaks the "same key, same layout" promise.
   */
  internal val memoKeyDeclineSites: MutableList<MemoKeyDecline> = ArrayList()

  internal class MemoKeyDecline(val file: String?, val start: Int, val end: Int, val function: String, val reason: String)

  /** Of those, how many got the one-shot re-init arm, i.e. memoise a lambda. */
  internal var memoArmedSites: Int = 0
    private set

  /**
   * Why no site could be armed in this module, or null when the arm was live. Reported in the
   * summary line, so "the arm declined this site" and "the arm was never emitted" can be told
   * apart.
   */
  internal val memoArmOffReason: String?
    get() = when {
      !memoReinitArm -> "not an iOS-simulator dynamic-cache compile"
      composerChangedIntFn == null -> "Composer.changed(Int) did not resolve on this classpath"
      booleanOrFn == null -> "kotlin.Boolean.or did not resolve on this classpath"
      else -> null
    }

  /** `com.skydoves.compose.hotswan.reload.HotSwanBlocks`, the registry, else null (no-op). */
  private val hotSwanBlocksObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_BLOCKS_CLASS_ID)

  /** `HotSwanBlocks.blockFor(key, baseline): (...) -> Any?`, else null. */
  private val blockForFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(BLOCK_FOR_CALLABLE_ID).firstOrNull()

  /** `HotSwanBlocks.consultValue(key, args, c)`, the value-composable consult, else null. */
  private val consultValueFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(CONSULT_VALUE_CALLABLE_ID).firstOrNull()

  private val arrayOfFn: IrSimpleFunctionSymbol =
    pluginContext.referenceFunctions(ARRAY_OF_CALLABLE_ID).first()

  /**
   * `androidx.compose.runtime.internal.composableLambda(composer, key, tracked, block)`, the
   * non-`@Composable` equivalent of `rememberComposableLambda`. A post-Compose IR pass cannot call
   * a `@Composable` correctly (`referenceFunctions` yields the frontend symbol, which fails to
   * link).
   */
  private val composableLambdaFactoryFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(COMPOSABLE_LAMBDA_FACTORY_CALLABLE_ID).firstOrNull()

  /** `androidx.compose.runtime.internal.ComposableLambda` (the `invoke` overloads), else null. */
  private val composableLambdaClass: IrClassSymbol? =
    pluginContext.referenceClass(COMPOSABLE_LAMBDA_CLASS_ID)

  /**
   * `HotSwanBlocks.recordComposition(key: Int, composer: Composer)`, else null. It hands the
   * runtime the live composition, which arms the slot gate (`SlotKeyDiffer`, `install` /
   * `finishReloadGate`); without it the gate would accept every op-stream unchecked. It takes the
   * `Composer` (not `CompositionData`, whose getter name differs between backends), which also lets
   * the runtime drive the gate's post-settle verdict itself. Resolved separately from [available],
   * so an older runtime without it still gets adapters, with the gate unarmed.
   */
  private val recordCompositionFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(RECORD_COMPOSITION_CALLABLE_ID).firstOrNull()

  /**
   * `androidx.compose.runtime.Composer`, which carries the replace-group bracket the value adapter
   * wraps its body in ([startReplaceGroupFn] / [endReplaceGroupFn]), else null (no-op).
   */
  private val composerClass: IrClassSymbol? = pluginContext.referenceClass(COMPOSER_CLASS_ID)

  /**
   * `Composer.startReplaceGroup(key)`, the group that gives a value composable something for the
   * slot gate to scope to (see [VALUE_PROLOGUE_ADMISSION_ENABLED]). Resolved from the class, as
   * works on Kotlin/Native, by name and arity; `startReplaceableGroup` is the pre-1.7 fallback. If
   * either half of the bracket is missing, [tryTransformValue] declines: half a bracket unbalances
   * the composer.
   */
  private val startReplaceGroupFn: IrSimpleFunctionSymbol? =
    composerMember(listOf(START_REPLACE_GROUP, START_REPLACEABLE_GROUP), regularParams = 1)

  /** `Composer.endReplaceGroup()`, the mandatory counterpart of [startReplaceGroupFn]. */
  private val endReplaceGroupFn: IrSimpleFunctionSymbol? =
    composerMember(listOf(END_REPLACE_GROUP, END_REPLACEABLE_GROUP), regularParams = 0)

  /**
   * Every one-argument `Composer.changed` overload by parameter type (`kotlin.Any?` and the eight
   * primitives), for the keys [BaselineRemapper.everyCaptureKeyed] adds. Each key uses the overload
   * Compose would: the primitive one for a primitive (or a value class unboxed to one), `Any?`
   * otherwise.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private val composerChangedByType: Map<String, IrSimpleFunctionSymbol> =
    composerClass?.owner?.functions
      ?.filter { m -> m.name.asString() == COMPOSER_CHANGED && m.parameters.count { it.kind == IrParameterKind.Regular } == 1 }
      ?.associate { m ->
        val t = m.parameters.first { it.kind == IrParameterKind.Regular }.type
        (if (t.isNullable()) "?" else t.classFqName?.asString() ?: "?") to m.symbol
      }
      .orEmpty()

  /**
   * `Composer.changed(value: Int)`, resolved by parameter type rather than arity, because `changed`
   * is overloaded for every primitive plus `Any?` and `changed(Any?)` would box the salt on every
   * composition. Null (other Compose versions) turns [memoReinitArm] off for that compile.
   */
  private val composerChangedIntFn: IrSimpleFunctionSymbol? =
    composerClass?.owner?.functions?.firstOrNull { m ->
      m.name.asString() == COMPOSER_CHANGED &&
        m.parameters.count { it.kind == IrParameterKind.Regular } == 1 &&
        m.parameters.first { it.kind == IrParameterKind.Regular }.type == pluginContext.irBuiltIns.intType
    }?.symbol

  /**
   * `kotlin.Boolean.or`, the non-short-circuiting disjunction, which matters: `||` would skip the
   * honest predicate whenever the arm is true, so the `Composer.changed` slots that predicate
   * writes would be missing on exactly the composition that re-initialises the memo, corrupting the
   * slot table. Compose emits the same operator between two `changed` probes for the same reason.
   */
  private val booleanOrFn: IrSimpleFunctionSymbol? =
    pluginContext.irBuiltIns.booleanClass.owner.functions.firstOrNull { m ->
      m.name.asString() == BOOLEAN_OR &&
        m.parameters.count { it.kind == IrParameterKind.Regular } == 1
    }?.symbol

  /**
   * `kotlin.Int` members the unstatic rewrite builds a non-constant mask from; null when any is
   * missing, in which case a non-constant mask is left as Compose wrote it.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private val intBitOps: Map<String, IrSimpleFunctionSymbol>? = run {
    val fns = pluginContext.irBuiltIns.intClass.owner.functions.toList()
    fun op(name: String, regular: Int): IrSimpleFunctionSymbol? = fns.firstOrNull { m ->
      val regs = m.parameters.filter { it.kind == IrParameterKind.Regular }
      m.name.asString() == name && regs.size == regular && regs.all { it.type == pluginContext.irBuiltIns.intType }
    }?.symbol
    val ops = listOf(
      "and" to op("and", 1),
      "or" to op("or", 1),
      "ushr" to op("ushr", 1),
      "times" to op("times", 1),
      "inv" to op("inv", 0),
    )
    if (ops.any { it.second == null }) null else ops.associate { it.first to it.second!! }
  }

  /** The first [composerClass] member named by [names] (in order) taking [regularParams] args. */
  private fun composerMember(names: List<String>, regularParams: Int): IrSimpleFunctionSymbol? {
    val members = composerClass?.owner?.functions?.toList() ?: return null
    for (name in names) {
      members.firstOrNull { m ->
        m.name.asString() == name &&
          m.parameters.count { it.kind == IrParameterKind.Regular } == regularParams
      }?.let { return it.symbol }
    }
    return null
  }

  /**
   * The `ComposableLambda.invoke` overload for [valueParamCount] parameters:
   * `invoke(p1..pN, c, changed)` for N up to 9, `invoke(p1..pN, c, changed, changed1)` for N in
   * 10..18 (the mask bits overflow one Int). The `Composer` at regular index N identifies the
   * overload. Null when absent or N > 18.
   */
  private fun composableLambdaInvokeFor(valueParamCount: Int): IrSimpleFunctionSymbol? =
    composableLambdaClass?.owner?.functions?.firstOrNull { fn ->
      if (fn.name.asString() != "invoke") return@firstOrNull false
      val regular = fn.parameters.filter { it.kind == IrParameterKind.Regular }
      if (regular.getOrNull(valueParamCount)?.type?.classFqName != COMPOSER_FQN) return@firstOrNull false
      when (regular.size) {
        valueParamCount + 2 -> true // invoke(p1..pN, c, changed)
        valueParamCount + 3 -> // invoke(p1..pN, c, changed, changed1)
          regular.getOrNull(valueParamCount + 1)?.type?.classFqName?.asString() == "kotlin.Int" &&
            regular.getOrNull(valueParamCount + 2)?.type?.classFqName?.asString() == "kotlin.Int"
        else -> false
      }
    }?.symbol

  private val available: Boolean =
    hotSwanBlocksObject != null &&
      blockForFn != null &&
      composableLambdaFactoryFn != null &&
      composableLambdaClass != null

  /**
   * The FQNs of the four required runtime symbols missing from this classpath, so the warning names
   * the cause. A `com.skydoves...` name means the HotSwan iOS runtime is missing or stale (it ships
   * once per Kotlin line); an `androidx.compose...` name means the Compose runtime lacks the
   * internal lambda factory. Empty iff [available].
   */
  private val missingRuntimeSymbols: List<String> = buildList {
    if (hotSwanBlocksObject == null) add(HOTSWAN_BLOCKS_CLASS_ID.asSingleFqName().asString())
    if (blockForFn == null) add("${BLOCK_FOR_CALLABLE_ID.classId?.asSingleFqName()}.${BLOCK_FOR_CALLABLE_ID.callableName}")
    if (composableLambdaFactoryFn == null) {
      add("${COMPOSABLE_LAMBDA_FACTORY_CALLABLE_ID.packageName}.${COMPOSABLE_LAMBDA_FACTORY_CALLABLE_ID.callableName}")
    }
    if (composableLambdaClass == null) add(COMPOSABLE_LAMBDA_CLASS_ID.asSingleFqName().asString())
  }

  /**
   * Walks [moduleFragment] and rewrites every eligible composable into the reloadable adapter
   * shape: the `@Reloadable` ones in marker mode, or every eligible one in [blanket] mode. Returns
   * the set of functions transformed (empty when the runtime is absent or nothing is eligible); the
   * caller excludes them from the registry prologue pass.
   */
  fun inject(moduleFragment: IrModuleFragment): Set<IrSimpleFunction> {
    val transformed = LinkedHashSet<IrSimpleFunction>()
    val visitor = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        element.acceptChildrenVoid(this)
      }

      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        if (available) {
          if (tryTransform(declaration)) transformed.add(declaration)
        } else if (isAdapterCandidate(declaration)) {
          // Without the runtime nothing in this module can be socket-reloadable, a module-wide
          // cause. Still count the candidates so the sidecar reports "N candidates, 0 adapted,
          // adapterRuntimeAvailable: false", which answers "why zero adapters".
          candidateCount++
        }
        declaration.acceptChildrenVoid(this)
      }
    }
    moduleFragment.acceptChildrenVoid(visitor)
    reportExclusions(moduleFragment, adaptedCount = transformed.size)
    return transformed
  }

  /**
   * Whether a declaration is an adapter candidate, i.e. whether a decline is worth reporting: a
   * user-written (`DEFINED`) `@Composable` targeted by the current mode (every one in blanket mode,
   * only `@Reloadable` ones in marker mode). Synthetic declarations are excluded, since the walk
   * also visits lifted lambdas. A non-Unit return is still a candidate and reported as
   * [AdapterSkipReasonCode.NON_UNIT_RETURN], so the report accounts for every source `@Composable`.
   */
  private fun isAdapterCandidate(fn: IrSimpleFunction): Boolean {
    if (fn.origin != IrDeclarationOrigin.DEFINED) return false
    if (fn.annotationsCompat.none { it.type.classFqName == COMPOSABLE_FQN }) return false
    return blanket || fn.annotationsCompat.any { it.type.classFqName == RELOADABLE_FQN }
  }

  /**
   * Records (when [candidate]) that [fn] was declined for [code] with [detail] and returns `false`,
   * so every decline path in [tryTransform] reads `return decline(...)` and the report stays
   * complete. [alsoWarn] also prints the detail.
   */
  private fun decline(
    fn: IrSimpleFunction,
    candidate: Boolean,
    code: AdapterSkipReasonCode,
    detail: String,
    alsoWarn: Boolean = false,
  ): Boolean {
    if (alsoWarn) warn(detail)
    if (candidate) {
      declined += AdapterExclusionRecord(
        key = fn.hotswanReloadableSubjectKey(),
        fqName = fn.fqNameWhenAvailable?.asString() ?: fn.name.asString(),
        reasonCode = code,
        detail = detail,
        sourceFile = fn.fileOrNull?.fileEntry?.name,
      )
    }
    return false
  }

  /** What `fqNameWhenAvailable` renders for a lambda. See [callersByExcludedFqName]. */
  private val ANONYMOUS_FQ_SEGMENT = "<anonymous>"

  /**
   * Excluded FQN to the subject keys of the declarations that call it, sorted.
   *
   * One extra walk of the module, done here because [declined] is only complete at this point. See
   * [AdapterExclusionRecord.callers] for why the edge is needed.
   */
  private fun callersByExcludedFqName(moduleFragment: IrModuleFragment): Map<String, List<String>> {
    if (declined.isEmpty()) return emptyMap()
    val excluded = declined.mapTo(HashSet()) { it.fqName }
    val out = LinkedHashMap<String, MutableSet<String>>()
    var enclosing: String? = null
    moduleFragment.acceptVoid(
      object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        override fun visitSimpleFunction(declaration: IrSimpleFunction) {
          val outer = enclosing
          // The subject key, not the FQN: the router compares a caller against manifest keys, which
          // carry a parameter signature (`X.Screen(kotlin.Function1,...)`), so a bare FQN never
          // matches. The exclusion's own `key` field uses the same form.
          val name = declaration.hotswanReloadableSubjectKey()
            ?: declaration.fqNameWhenAvailable?.asString()
            ?: declaration.name.asString()
          // A lambda does not become the caller. `fqNameWhenAvailable` renders one as
          // `demo.Caller.<anonymous>`, which no manifest key carries, and nearly every Compose call
          // site is inside a lambda. Keeping the outer name attributes the call to the nearest
          // declaration the manifest can name.
          if (!name.contains(ANONYMOUS_FQ_SEGMENT)) enclosing = name
          declaration.acceptChildrenVoid(this)
          enclosing = outer
        }

        override fun visitCall(expression: IrCall) {
          val callee = expression.symbol.owner
          val name = callee.fqNameWhenAvailable?.asString() ?: callee.name.asString()
          val from = enclosing
          // `from != name` drops direct recursion, which is not an edge the router can act on.
          if (name in excluded && from != null && from != name) {
            out.getOrPut(name) { linkedSetOf() } += from
          }
          expression.acceptChildrenVoid(this)
        }
      },
    )
    return out.mapValues { (_, callers) -> callers.sorted() }
  }

  /**
   * Writes the exclusion sidecar and one aggregate compiler message (details stay in the JSON), as
   * `WARNING` only when there were candidates but nothing was adapted. Uses the message collector,
   * since the Kotlin daemon swallows stdout. Best effort.
   */
  private fun reportExclusions(moduleFragment: IrModuleFragment, adaptedCount: Int) {
    if (candidateCount == 0 && declined.isEmpty()) return
    val callerEdges = callersByExcludedFqName(moduleFragment)
    val declinedWithCallers = declined.map { it.copy(callers = callerEdges[it.fqName].orEmpty()) }
    val outFile = runCatching {
      // The fallback must be a `src`-rooted file, not just the first module file: a KMP module
      // often starts with generated sources that cannot anchor the walk, and `outputDirectory` is
      // null on Kotlin/Native, so an unfiltered pick would skip the write and leave a stale
      // sidecar. See [AdapterSubjectsManifestWriter.canAnchorModuleBuildDir].
      val sourcePath = declined.firstNotNullOfOrNull { it.sourceFile }
        ?: moduleFragment.files.firstOrNull {
          AdapterSubjectsManifestWriter.canAnchorModuleBuildDir(it.fileEntry.name)
        }?.fileEntry?.name
        ?: moduleFragment.files.firstOrNull()?.fileEntry?.name
      (sidecarBuildDir?.let { File(it, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH) } ?: AdapterSubjectsManifestWriter.exclusionsOutputFileFor(sourcePath, outputDirectory))?.let { f ->
        AdapterSubjectsManifestWriter.writeExclusions(
          outputFile = f,
          records = declinedWithCallers,
          candidateCount = candidateCount,
          adaptedCount = adaptedCount,
          blanket = blanket,
          runtimeAvailable = available,
        )
      }
    }.getOrNull()
    val histogram = declined.groupingBy { it.reasonCode.code }.eachCount()
      .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
      .joinToString(", ") { "${it.key}=${it.value}" }
    val severity =
      if (candidateCount > 0 && adaptedCount == 0) {
        CompilerMessageSeverity.WARNING
      } else {
        CompilerMessageSeverity.INFO
      }
    runCatching {
      messageCollector.report(
        severity,
        "[HotSwan v2] reloadable adapters: $adaptedCount/$candidateCount candidate @Composable(s) " +
          "(mode=${if (blanket) "blanket" else "marker"}" +
          (
            if (available) {
              ""
            } else {
              ", reload runtime ABSENT — not on this classpath: ${missingRuntimeSymbols.joinToString(", ")}"
            }
            ) + "); " +
          "${declined.size} left native" +
          (if (histogram.isEmpty()) "" else " [$histogram]") +
          memoArmCensus() +
          (outFile?.let { " — per-composable reasons: ${it.absolutePath}" } ?: ""),
      )
    }
    reportComposerHolderContractBreak(adaptedCount)
  }

  /**
   * The memo arm's part of the summary line: `memoArm=armed/sites` when the arm is live (only sites
   * that memoise a lambda are armed), `memoArm=OFF (reason)` when it could not be emitted
   * ([memoArmOffReason]), or `""` when no carried body memoises anything.
   */
  private fun memoArmCensus(): String {
    if (memoCacheSites == 0) return ""
    val off = memoArmOffReason
      ?: return "; memoArm=$memoArmedSites/$memoCacheSites" +
        if (memoKeysAdded > 0 || memoKeyDeclines > 0) {
          " (+$memoKeysAdded static capture key(s) at $memoKeyedSites site(s), $memoKeyDeclines declined)"
        } else {
          ""
        }
    return "; memoArm=OFF ($off), $memoCacheSites memoised site(s) carried unarmed"
  }

  /**
   * A separate `STRONG_WARNING` for [AdapterSkipReasonCode.COMPOSER_HOLDER_UNRECOGNIZED], which
   * means HotSwan's model of the Compose lowering is out of date and the socket fast path is down,
   * not that the user's code is ineligible. In the summary line it would look like "no adaptable
   * composables". The IDE hides warnings under `-q`, so the exclusion sidecar carries the same
   * signal, and the discriminator in [tryTransform] is conservative because `allWarningsAsErrors`
   * would turn a false positive into a failed build.
   */
  private fun reportComposerHolderContractBreak(adaptedCount: Int) {
    val broken = declined.count {
      it.reasonCode == AdapterSkipReasonCode.COMPOSER_HOLDER_UNRECOGNIZED
    }
    if (broken == 0) return
    // Two independent facts: `reloadDead` (nothing in the module adapted, keyed on `adaptedCount`)
    // and `allBroken` (every candidate broke this way, keyed on `broken`). A module with 1 break
    // and 49 benign exclusions is `reloadDead` but not `allBroken`.
    val reloadDead = adaptedCount == 0
    val allBroken = broken == candidateCount
    runCatching {
      messageCollector.report(
        CompilerMessageSeverity.STRONG_WARNING,
        "[HotSwan v2] " +
          (if (reloadDead) "HOT RELOAD IS DISABLED for this module" else "hot reload is degraded") +
          " — $broken Compose-lowered @Composable(s)" +
          (if (allBroken) " (ALL $candidateCount candidate(s))" else " of $candidateCount candidate(s)") +
          " have a `startRestartGroup` envelope whose group composer HotSwan could not identify. " +
          "HotSwan recognizes two lowered shapes — a top-level `\$composer` local (Kotlin/Native) and an " +
          "assignable `\$composer` parameter reassigned by `startRestartGroup` (Kotlin/JVM) — and this " +
          "build matched NEITHER, which normally means the Compose compiler changed how it lowers " +
          "@Composable. This is a HotSwan/Compose version incompatibility, NOT something to fix in your " +
          "code: " +
          (
            if (reloadDead) {
              "no composable in this module is socket-reloadable, so every hot reload will fall back to " +
                "the slow leg (or fail). Please report this with your Compose compiler version."
            } else {
              "those composables are not socket-reloadable. Please report this with your Compose " +
                "compiler version."
            }
            ),
      )
    }
  }

  /** @return true iff [fn] was eligible and had its body rewritten into the reloadable adapter shape. */
  private fun tryTransform(fn: IrSimpleFunction): Boolean {
    // Candidacy is decided once, up front, and gates every `decline(...)` below, so a decline is
    // only recorded for a declaration this pass targeted (see [isAdapterCandidate]). It only
    // affects reporting.
    val candidate = isAdapterCandidate(fn)
    if (candidate) candidateCount++
    if (fn.origin != IrDeclarationOrigin.DEFINED) return false
    // [isAdapterCandidate] is only a reporting gate, and the visitor calls this for every function,
    // so enforce `@Composable` here: otherwise a function with a `Composer` parameter and no
    // `@Composable` (`fun f(c: Composer): T`) would be claimed as a value composable on its
    // signature alone.
    if (fn.annotationsCompat.none { it.type.classFqName == COMPOSABLE_FQN }) return false
    if (fn.returnType != pluginContext.irBuiltIns.unitType) {
      // A value composable has no restart group of its own (invalidation rides the caller's scope),
      // so the restart-envelope shell does not apply; it takes the prologue-consult adapter
      // instead.
      return tryTransformValue(fn, candidate)
    }
    val body = fn.body as? IrBlockBody
      ?: return decline(
        fn, candidate, AdapterSkipReasonCode.NO_BLOCK_BODY,
        "has no block body (expression-bodied / abstract / expect); nothing to extract — left native.",
      )
    // Marker mode: only `@Reloadable` composables. Blanket mode: every eligible `@Composable`
    // except `@ComposableThunk` exit targets and bodies already calling `HotSwanBlocks.blockFor`
    // (wrapping those again would give one composable two registry keys).
    if (!blanket) {
      if (fn.annotationsCompat.none { it.type.classFqName == RELOADABLE_FQN }) return false
    } else {
      if (fn.annotationsCompat.any { it.type.classFqName == COMPOSABLE_THUNK_FQN }) {
        return decline(
          fn,
          candidate,
          AdapterSkipReasonCode.EXIT_THUNK_TARGET,
          "is a `@ComposableThunk` EXIT target (owned by the thunk injector, not a reload subject) — " +
            "left native.",
        )
      }
      if (bodyReferencesAdapterRuntime(body)) {
        return decline(
          fn,
          candidate,
          AdapterSkipReasonCode.BODY_HAS_ADAPTER_RUNTIME,
          "its lowered body already calls `HotSwanBlocks.blockFor` — it is a HAND-WRITTEN HotSwan " +
            "adapter, and blanket mode refuses to double-wrap it (two registry keys for one composable) " +
            "— left native. Its own `blockFor` key stays reloadable.",
        )
      }
    }
    val fqName = fn.fqNameWhenAvailable?.asString()
      ?: return decline(
        fn, candidate, AdapterSkipReasonCode.NO_FQ_NAME,
        "has no resolvable fully-qualified name, so no stable funKey can be formed — left native.",
      )
    // funKey = "<fqName>(<receiverToken...>,<param-type-fqns>)".hashCode(): the parameter signature
    // tells overloads apart, and the receiver tokens tell an extension or context declaration apart
    // from a same-package top-level one. See [composableFunKeyString].
    val key = composableFunKey(fqName, fn)

    // Not Compose-lowered (the sentinel would already have failed); skip defensively.
    val composerParam = fn.parameters.firstOrNull {
      it.kind != IrParameterKind.DispatchReceiver && it.type.classFqName == COMPOSER_FQN
    } ?: return decline(
      fn, candidate, AdapterSkipReasonCode.NOT_COMPOSE_LOWERED,
      "`$fqName` has no `Composer` parameter — it was not Compose-lowered when this pass ran " +
        "(check compiler-plugin order: Compose must run BEFORE HotSwan) — left native.",
    )

    // ── Eligibility guards ──
    // The baseline extraction deep-copies the body and remaps `$composer`, the block parameters,
    // `$changed` and an `object`'s `this`. Anything else from outside would leave a capturing
    // (looping) baseline or a dangling local, so such shapes are declined and left to the registry
    // prologue.
    //
    // (1) Receivers. A dispatch receiver is admitted (`fqName` carries the class); an `object`'s
    //     `this` is rewritten to the singleton read, and any other read of `this` is caught by
    //     guard (3). Extension and context receivers are admitted: the key carries a `^ext:` /
    //     `^ctx:` token per receiver ([composableFunKeyString]) and the receiver is threaded as a
    //     leading block parameter ([hotswanBlockParams]). Refused: names that are not unique
    //     (members of anonymous or local classes, receiver types without an identifying token).
    val nonRegular = fn.parameters.filter { it.kind != IrParameterKind.Regular }
    if (!receiverAdmissionEnabled() && nonRegular.isNotEmpty()) {
      // The behaviour without receiver admission, behind [RECEIVER_ADMISSION_ENABLED].
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` is a member/extension/context @Composable (has a dispatch/extension/context " +
          "receiver); the baseline extraction can't remap the receiver → it would be captured (recompose " +
          "loop) — left native.",
        alsoWarn = true,
      )
    }
    val receiverParams = fn.hotswanReceiverParams()
    if (!receiverKeyAdmissionEnabled() && receiverParams.isNotEmpty()) {
      // The behaviour without receiver-key admission, behind [RECEIVER_KEY_ADMISSION_ENABLED].
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` is an extension/context @Composable; the funKey signature carries only the REGULAR " +
          "value params (the same derivation the producer and the runtime re-derive), so its key would " +
          "collide with a same-named top-level composable in the same package — left native.",
        alsoWarn = true,
      )
    }
    val dispatchReceivers = nonRegular.filter { it.kind == IrParameterKind.DispatchReceiver }
    if (dispatchReceivers.size > 1 || nonRegular.size != dispatchReceivers.size + receiverParams.size) {
      // Unreachable for any shape Kotlin produces today (at most one dispatch receiver, and the
      // four `IrParameterKind`s are covered by the two lists above); kept so a future parameter
      // kind gets an honest message instead of silently leaving the block parameter space.
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` has ${nonRegular.size} non-regular parameters, which is not a shape this pass models " +
          "— left native.",
        alsoWarn = true,
      )
    }
    val dispatchReceiver = dispatchReceivers.singleOrNull()
    // A member of an anonymous or local class has no key-stable FQN; see
    // [addressableReceiverClassOf].
    if (dispatchReceiver != null && addressableReceiverClassOf(dispatchReceiver) == null) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` is a member of an anonymous or local class, whose fq-name does not uniquely identify " +
          "it within its file, so no collision-free funKey can be formed — left native.",
        alsoWarn = true,
      )
    }
    // ...and the same for every extension or context receiver type; see
    // [receiverKeyTokenIsAddressable].
    receiverParams.firstOrNull { !receiverKeyTokenIsAddressable(it) }?.let { unaddressable ->
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` has a receiver (`${unaddressable.name.asString()}`) whose type renders no identifying " +
          "funKey token — an anonymous/local class, or a type parameter this pass cannot index — so no " +
          "collision-free funKey can be formed — left native.",
        alsoWarn = true,
      )
    }
    // The singleton the baseline may substitute for `this`, or null for a live instance receiver
    // (guard
    // (3) then refuses any body that reads it).
    val dispatchObject: IrClass? = dispatchReceiver?.let { dispatchObjectOf(it) }

    // The block parameters ([hotswanBlockParams]: extension and context receivers, then source
    // parameters) are shared with the funKey, the registry prologue and the producer's
    // `OP_LOAD_PARAM` indices. N = 0 maps to `invoke(c, changed)`.
    val blockParams = fn.hotswanBlockParams()
    val invokeFn = composableLambdaInvokeFor(blockParams.size) ?: return decline(
      fn, candidate, AdapterSkipReasonCode.ARITY_UNSUPPORTED,
      "`$fqName` has ${blockParams.size} source value parameter(s); no " +
        "`ComposableLambda.invoke` overload matches that arity (supported: 0..18) — left native.",
      alsoWarn = true,
    )
    // The two-`changed` shape (arity above 9): the resolved invoke carries a second `changed1: Int`
    // (N + 3 regular parameters). The baseline mirrors it with a trailing `changed1` parameter.
    val twoChanged =
      invokeFn.owner.parameters.count { it.kind == IrParameterKind.Regular } == blockParams.size + 3

    // (2) Defaults: Compose adds a `$default` mask and emits
    //     `if ($default and <bit> != 0) p = <default>`.
    //     The invoke ABI has no `$default` slot, so composer-free inits are moved into `fn` before
    //     the invoke and dropped from the baseline; inits that touch the composer take the
    //     keep-in-place splice or decline ([COMPOSABLE_DEFAULT_GROUP], [SLOT_WRITING_DEFAULT]).
    val defaultParam = fn.parameters.firstOrNull { it.name.asString() == PARAM_DEFAULT }
    if (blockParams.any { it.defaultValue != null } && defaultParam == null) {
      // A surviving frontend default without a `$default` synthetic means Compose did not lower the
      // default init into the body; there is nothing to lift, so leave it native.
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.DEFAULT_NO_SYNTHETIC,
        "`$fqName` has a source parameter with a surviving frontend default but no `\$default` synthetic " +
          "(unexpected pre-lowering shape); nothing to lift — left native.",
        alsoWarn = true,
      )
    }

    // (3) A skippable body that forwards `$dirty` to a child is caught after extraction by the
    //     `referencesForeignValues` guard; a `$dirty` use only inside the stripped trace marker is
    //     fine.

    // The lowered restartable body: an optional `$composer` local (Kotlin/Native), the
    // `startRestartGroup` store, the `$dirty` prologue (skippable only), the skip `WHEN`
    // (`if ($composer.shouldExecute(...)) { <user body> } else { skipToGroupEnd() }`) and
    // `endRestartGroup()?.updateScope { ... }`. The composer holder differs by backend; see
    // [composerHolderOf].
    val statements = body.statements
    val startIdx = statements.indexOfFirst { containsCall(it, START_RESTART_GROUP) }
    val endIdx = statements.indexOfLast { containsCall(it, END_RESTART_GROUP) }
    // A complete restart-group envelope at the body's own level means this is a restartable
    // composable, so failing to find its composer is a HotSwan bug and gets the loud code.
    // Own-level, matching the holder probe ([startRestartGroupAssignTarget]), so a nested
    // composable lambda's envelope cannot trigger it on a healthy build.
    val ownLevelEnvelope = endIdx > startIdx &&
      statements.any { containsCallOwnLevel(it, START_RESTART_GROUP) } &&
      statements.any { containsCallOwnLevel(it, END_RESTART_GROUP) }
    // The group-composer holder, resolved across both lowered shapes ([composerHolderOf]).
    val composerHolder = composerHolderOf(statements, startIdx, fn)
      ?: return decline(
        fn, candidate,
        if (ownLevelEnvelope) {
          AdapterSkipReasonCode.COMPOSER_HOLDER_UNRECOGNIZED
        } else {
          AdapterSkipReasonCode.NO_COMPOSER_LOCAL
        },
        if (ownLevelEnvelope) {
          "`$fqName` HAS a `startRestartGroup` envelope but HotSwan could not identify the declaration " +
            "holding its group composer — neither a top-level `\$composer` local nor an assignable " +
            "`\$composer` parameter assigned by `startRestartGroup`. This Compose version's lowered " +
            "composable shape is one HotSwan does not recognize; left native."
        } else {
          "`$fqName` has no local `\$composer` var — unexpected shape, left native."
        },
        alsoWarn = true,
      )
    if (startIdx < 0 || endIdx <= startIdx) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.NO_RESTART_GROUP_ENVELOPE,
        "`$fqName` has no recognizable startRestartGroup/endRestartGroup envelope " +
          "(start=$startIdx end=$endIdx) — left native.",
        alsoWarn = true,
      )
    }
    // ── Early exits ──
    // An early `return` makes Compose emit a second `endRestartGroup()?.updateScope { ... }` inside
    // the relocated region, and the splice emits `fn`'s own close after the invoke, so a verbatim
    // copy would close the group twice. [stripEarlyExitCleanups] removes the exit's close on the
    // copy below (the `return` is re-targeted to the lambda); without early-return admission the
    // composable declines. Detected as an own-level `endRestartGroup` in the region before `fn`'s
    // own close at `endIdx`.
    val hasEarlyExit = statements.subList(startIdx + 1, endIdx).any { containsCallOwnLevel(it, END_RESTART_GROUP) }
    if (hasEarlyExit && !earlyReturnAdmissionEnabled()) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.EARLY_RETURN_GROUP_EXIT,
        "`$fqName` returns early from its `@Composable` body, so Compose emits a second " +
          "`endRestartGroup()` cleanup INSIDE the region the adapter relocates; relocating it would close " +
          "the restart group twice (slot-table corruption) and dropping it would delete the guard clause " +
          "from the shipped build — left native, so this composable reloads via the full warm-restart path " +
          "instead.",
        alsoWarn = true,
      )
    }
    // An exit from inside an inline composable's content is a `return` to `fn` nested in the lambda
    // passed to the inline call, which the own-level probe above cannot see. Compose ends its
    // groups through `endToMarker` to a marker captured before the relocated region, which nothing
    // here relocates, so the composable is declined.
    if (statements.subList(startIdx + 1, endIdx).any { returnsToFnFromNestedFunction(it, fn) }) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.EARLY_RETURN_GROUP_EXIT,
        "`$fqName` returns early from inside an inline composable's content, and Compose ends that exit's " +
          "groups through `endToMarker` to a marker captured before the region the adapter relocates. It is " +
          "left native, so this composable reloads via the full warm-restart path instead.",
        alsoWarn = true,
      )
    }
    val changedParam = fn.parameters.firstOrNull { it.name.asString() == PARAM_CHANGED }
    val changed1Param = fn.parameters.firstOrNull { it.name.asString() == PARAM_CHANGED1 }

    // Compose reroutes a defaulted parameter through a shadow local `var <p> = <p>` declared before
    // `startRestartGroup` (in the prefix the splice keeps); the default init writes it and the body
    // reads it. Map each block parameter to its shadow so the baseline remaps it like the
    // parameter.
    val survivingPrefix = statements.subList(0, startIdx + 1)
    val origShadows: Map<IrValueSymbol, IrVariable> =
      blockParams.mapNotNull { p -> shadowLocalFor(survivingPrefix, p.symbol)?.let { p.symbol to it } }.toMap()

    // ── Slotted defaults (see [SLOTTED_DEFAULTS_ADMISSION_ENABLED]) ──
    // A `@Composable` / `CompositionLocal` default wraps all default inits in a slotted
    // `startDefaults()...endDefaults()` group, which must not move. Nothing is lifted; the shell is
    // spliced after `endDefaults()`. A shape that does not isolate declines.
    val slottedRegion: SlottedDefaultsRegion? = if (defaultParam == null) {
      null
    } else if (!containsCall(body, START_DEFAULTS)) {
      // The ungrouped slot-writing shape (`= remember { ... }`) has no `startDefaults()` group for
      // the grouped locator to find, and the static lift must not move it. Same splice.
      val ungrouped = ungroupedSlotWritingRegionOf(body, startIdx, endIdx, defaultParam.symbol)
      when {
        ungrouped == null -> null // Not this shape, or it did not isolate: the paths below decide.
        slotWritingAdmissionEnabled() -> ungrouped
        else -> return decline(
          fn,
          candidate,
          AdapterSkipReasonCode.SLOT_WRITING_DEFAULT,
          "`$fqName` has a defaulted parameter whose default expression touches the composer (canonically " +
            "`= remember { … }`). The shape IS the keep-in-place one, but slot-writing-defaults adaptation " +
            "is switched OFF for this compile (see `SLOT_WRITING_DEFAULT_ADMISSION_ENABLED`, which SHIPS " +
            "on). Left native, so this composable reloads via the full warm-restart path instead.",
          alsoWarn = true,
        )
      }
    } else {
      val region = slottedDefaultsRegionOf(body, startIdx, endIdx)
      if (region != null && slottedAdmissionEnabled()) {
        region
      } else {
        return decline(
          fn,
          candidate,
          AdapterSkipReasonCode.COMPOSABLE_DEFAULT_GROUP,
          if (region == null) {
            "`$fqName` has a `@Composable`/`CompositionLocal`-valued default (opens a slotted " +
              "`startDefaults()` group), but the group did not isolate as the supported leading-run shape (a " +
              "`shouldExecute` execute branch opening with `startDefaults()` and a single `endDefaults()`); " +
              "splicing the adapter anywhere else could perturb slot structure — left native."
          } else {
            "`$fqName` has a `@Composable`/`CompositionLocal`-valued default (opens a slotted " +
              "`startDefaults()` group). The shape IS the supported leading-run one, but slotted-defaults " +
              "adaptation is switched OFF for this compile (see `SLOTTED_DEFAULTS_ADMISSION_ENABLED`, " +
              "which SHIPS on). Left native, so this composable reloads via the full warm-restart path " +
              "instead."
          },
          alsoWarn = true,
        )
      }
    }

    // ── (2) Static default-init lift ──
    // Collected from the original body (not the copy) so their symbols stay bound to `fn` when
    // moved. The same [isDefaultInit] predicate drives the baseline drop, so a missed init stays in
    // both and `referencesForeignValues` declines cleanly.
    val liftedDefaultInits: List<IrStatement> = if (defaultParam != null && slottedRegion == null) {
      val rawExec = rawExecutedBranch(body, startIdx, endIdx)
        ?: return decline(
          fn, candidate, AdapterSkipReasonCode.DEFAULT_NO_EXEC_BRANCH,
          "`$fqName` has `\$default` but no isolable executed branch — left native.",
          alsoWarn = true,
        )
      val inits = rawExec.filter { isDefaultInit(it, defaultParam.symbol) }
      if (inits.isEmpty()) {
        // A `$default` parameter but no recognizable `if ($default and ..) p = <default>` init;
        // lifting nothing would pass unresolved parameters to the invoke, so leave it native.
        return decline(
          fn,
          candidate,
          AdapterSkipReasonCode.DEFAULT_INIT_UNRECOGNIZED,
          "`$fqName` has a `\$default` param but no identifiable default-init `WHEN` — left native.",
          alsoWarn = true,
        )
      }
      // An inline `@Composable` default (`p = remember { ... }`) opens no group but still writes a
      // slot, so moving it would shift slots. Checked own-level on the inits about to move (a
      // hoisted `ComposableSingletons` lambda default writes nothing here).
      if (inits.any { touchesComposerOwnLevel(it) }) {
        return decline(
          fn,
          candidate,
          AdapterSkipReasonCode.SLOT_WRITING_DEFAULT,
          "`$fqName` has a defaulted parameter whose default expression touches the composer (canonically " +
            "`= remember { … }`, an INLINE `@Composable` that opens no `startDefaults()` group yet still " +
            "reads and writes a Compose slot). The static-defaults lift relocates default-inits out of the " +
            "skip envelope, which is slot-faithful only for a pure `and`/param-store — left native, so this " +
            "composable reloads via the full warm-restart path instead.",
          alsoWarn = true,
        )
      }
      // A lifted init lands in `fn`, where `fn`'s parameters and the surviving-prefix locals (the
      // shadow locals and the `$composer` local, all declared before `startRestartGroup`) stay in
      // scope; the splice deletes only the skip `WHEN`'s inner locals (`$dirty`, temporaries). A
      // static default init references only `$default` and its shadow local, so it passes. An init
      // that reached a local in the removed region (or a captured enclosing value) would dangle, so
      // it declines.
      val liftAllowed = fn.parameters.mapTo(HashSet<IrValueSymbol>()) { it.symbol }
      origShadows.values.forEach { liftAllowed.add(it.symbol) }
      if (referencesForeignValues(inits, liftAllowed)) {
        return decline(
          fn,
          candidate,
          AdapterSkipReasonCode.DEFAULT_INIT_FOREIGN_CAPTURE,
          "`$fqName`'s `\$default`-init references a non-param local in the removed region — left native.",
          alsoWarn = true,
        )
      }
      inits
    } else {
      emptyList()
    }

    // ── Build the baseline lambda `(a1..aN: Any?, c: Composer, changed: Int) -> Any?` ──
    val anyNType = pluginContext.irBuiltIns.anyNType
    val lambdaFn = pluginContext.irFactory.buildFun {
      startOffset = SYNTHETIC_OFFSET
      endOffset = SYNTHETIC_OFFSET
      name = Name.special("<anonymous>")
      visibility = DescriptorVisibilities.LOCAL
      returnType = anyNType
      origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
    }
    lambdaFn.parent = fn
    // a1..aN: Any?, one erased parameter per block parameter (cast back to its type by the
    // remapper).
    val aParams = blockParams.indices.map { idx ->
      lambdaFn.addValueParameter {
        name = Name.identifier("a${idx + 1}")
        type = anyNType
      }
    }
    // `c` is assignable: the extracted body may reassign the remapped composer, and the
    // `IrSetValue` needs an assignable target.
    val cParam = lambdaFn.addValueParameter {
      name = Name.identifier("c")
      type = composerHolder.type
      isAssignable = true
    }
    val changedLambdaParam =
      lambdaFn.addValueParameter {
        name = Name.identifier("changed")
        type = pluginContext.irBuiltIns.intType
      }
    // Two-`changed` (arity above 9): the baseline mirrors the invoke's second mask with a trailing
    // `changed1` parameter, which only matches the `ComposableLambdaImpl` block-arity contract.
    val changed1LambdaParam = if (twoChanged) {
      lambdaFn.addValueParameter {
        name = Name.identifier("changed1")
        type = pluginContext.irBuiltIns.intType
      }
    } else {
      null
    }

    // Deep-copy the whole body once (per-statement copies would break cross-statement local
    // references), then take only the pure user body (the skip `WHEN`'s execute branch, trace
    // markers stripped): no restart, skip or trace envelope, since the `ComposableLambdaImpl` the
    // adapter builds provides the restart group. The remapper then maps the group composer to `c`
    // and each parameter to `a_i`.
    val bodyCopy = body.deepCopyWithSymbols(lambdaFn) as IrBlockBody
    if (hasEarlyExit && !stripEarlyExitCleanups(bodyCopy, startIdx, endIdx, fn)) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.EARLY_RETURN_GROUP_EXIT,
        "`$fqName` returns early from its `@Composable` body, and one of its early exits is not a shape this " +
          "pass rewrites: it ends groups through `endToMarker`, or its restart close shares one expression with " +
          "another group's end, or the close survives the rewrite. It is left native, so this composable reloads " +
          "via the full warm-restart path instead.",
        alsoWarn = true,
      )
    }
    // The holder as seen by the copy, for the two shapes [composerHolderOf] resolves:
    //  - declared local: its declaration is inside the copied subtree, so the copy has a fresh
    //    symbol; find it by name;
    //  - reassigned parameter: a parameter of `fn`, declared outside the copied subtree, so the
    //    copy keeps the external reference and the original declaration is the copy's holder.
    val composerHolderCopy: IrValueDeclaration = if (composerHolder is IrVariable) {
      bodyCopy.statements.filterIsInstance<IrVariable>()
        .firstOrNull { it.name == composerHolder.name }
        ?: return decline(
          fn, candidate, AdapterSkipReasonCode.COPY_LOST_COMPOSER_LOCAL,
          "`$fqName` copy lost its `\$composer` var — left native.",
          alsoWarn = true,
        )
    } else {
      composerHolder
    }
    // Compose's `$dirty` skip-mask local (skippable bodies only). A read forwarded to a child
    // becomes `0` ("assume changed", as the interpreter passes); a read in a `Composer.cache`
    // predicate becomes the baseline's `changed`. See [BaselineRemapper]. Null for non-skippable
    // bodies.
    val dirtyLocalCopy = bodyCopy.statements.filterIsInstance<IrVariable>()
      .firstOrNull { it.name.asString() == DIRTY_LOCAL_NAME }
    // Arity above 10: the second skip-mask local (`val $dirty1 = $changed1`), handled like `$dirty`
    // (see [BaselineRemapper.srcDirty]).
    val dirty1LocalCopy = bodyCopy.statements.filterIsInstance<IrVariable>()
      .firstOrNull { it.name.asString() == DIRTY1_LOCAL_NAME }
    // The shadow locals as copied into the baseline (fresh symbols), which must be remapped to the
    // baseline's `a_i` or they would dangle into `fn`. The copy keeps the external `<p>` reference
    // in each shadow's initializer (the parameter is declared outside the copied subtree), so each
    // copied shadow is still matched by its original parameter symbol, index-aligned with
    // `blockParams` / `aParams`. Restricted to the surviving prefix, like [origShadows].
    val copyShadows: Map<IrValueSymbol, IrVariable> =
      blockParams.mapNotNull { p ->
        shadowLocalFor(bodyCopy.statements.subList(0, startIdx + 1), p.symbol)?.let { p.symbol to it }
      }.toMap()
    // Slotted path: the baseline is the post-`endDefaults()` slice of the copy's execute branch,
    // i.e. only the user body, which is what the producer's op-stream covers (defaults live in the
    // signature), so the kept native region and the interpreted stream never both run a statement.
    // The copy is isomorphic to `body`, so the same deterministic locator isolates the same region.
    val pureBody = if (slottedRegion != null) {
      extractPostDefaultsUserBody(bodyCopy, startIdx, endIdx, defaultParam?.symbol)
        ?: return decline(
          fn, candidate, AdapterSkipReasonCode.NO_ISOLABLE_USER_BODY,
          "`$fqName` — copy lost the slotted-defaults region shape, left native.",
          alsoWarn = true,
        )
    } else {
      extractPureUserBody(bodyCopy, startIdx, endIdx, defaultParam?.symbol)
        ?: return decline(
          fn, candidate, AdapterSkipReasonCode.NO_ISOLABLE_USER_BODY,
          "`$fqName` — could not isolate the user body from the skip envelope, left native.",
          alsoWarn = true,
        )
    }
    // Compose's own `$composer.changed(p_i)` / `changedInstance(p_i)` calls, taken from the copy's
    // `$dirty` prologue (which the splice drops) and keyed by parameter index. [BaselineRemapper]
    // re-plants them inside the baseline so a `Composer.cache` invalidation predicate gets a real
    // answer instead of `false`. They are taken from Compose because only Compose knows which
    // overload a parameter's stability calls for (`changed` for stable, `changedInstance` for
    // unstable).
    val paramChangedCalls = paramChangedCallsIn(
      bodyCopy,
      startIdx,
      endIdx,
      blockParams,
      listOfNotNull(dirtyLocalCopy, dirty1LocalCopy),
      copyShadows,
    )
    // A `super.` call is the one receiver read the singleton rewrite must not touch; see
    // [superCallIn]. Only checked for member composables.
    if (dispatchReceiver != null) {
      superCallIn(pureBody)?.let { superCall ->
        return decline(
          fn,
          candidate,
          AdapterSkipReasonCode.RECEIVER_SUPER_CALL,
          "`$fqName` calls `super.${superCall.symbol.owner.name.asString()}`; a super call is only legal " +
            "from inside its own class body, so it cannot be moved into the extracted baseline lambda — " +
            "left native.",
          alsoWarn = true,
        )
      }
    }
    val remapper = BaselineRemapper(
      srcComposerHolder = composerHolderCopy,
      srcValueParams = blockParams,
      srcChanged = changedParam,
      srcChanged1 = changed1Param,
      srcDirty = dirtyLocalCopy,
      srcDirty1 = dirty1LocalCopy,
      srcShadows = copyShadows,
      srcParamChangedCalls = paramChangedCalls,
      srcDispatchReceiver = dispatchReceiver,
      dstDispatchObject = dispatchObject,
      dstComposer = cParam,
      dstValueParams = aParams,
      dstChanged = changedLambdaParam,
      dstChanged1 = changed1LambdaParam,
      srcFn = fn,
      dstFn = lambdaFn,
      memoSalt = memoSaltFor(pureBody),
      delegates = LambdaCaptures.delegatesIn(pureBody),
    )
    val remappedPure = pureBody.map { it.transform(remapper, null) as IrStatement }

    // ── Guard (3): the extracted and remapped baseline must be self-contained ──
    // It may reference only the lambda's own parameters (`a_i`, `c`, `changed`) and locals it
    // declares. Any remaining reference to an outer local of `fn` would dangle and fail IR
    // validation; the typical offender is a skippable body forwarding `$dirty` to a child. A body
    // whose only `$dirty` use is in the stripped `traceEventStart` marker passes. `fn` is untouched
    // until the splice below, so a decline leaves it native for the registry prologue.
    val boundSymbols = buildSet {
      aParams.forEach { add(it.symbol) }
      add(cParam.symbol)
      add(changedLambdaParam.symbol)
      changed1LambdaParam?.let { add(it.symbol) }
    }
    // An instance receiver read is the same IR problem but reported as
    // [AdapterSkipReasonCode.RECEIVER_CAPTURE], the per-body form of the receiver check.
    when (val foreign = firstForeignValue(remappedPure, boundSymbols)) {
      null -> Unit
      dispatchReceiver?.symbol -> return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` is a member @Composable whose body reads its INSTANCE receiver `this`, which has no " +
          "compile-time value the extracted baseline could substitute (only an `object` receiver does); " +
          "capturing it would make the block non-singleton → recompose loop — left native.",
        alsoWarn = true,
      )
      else -> return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.BASELINE_FOREIGN_CAPTURE,
        "`$fqName`'s extracted baseline references an outer local the adapter can't remap (e.g. a " +
          "skippable `\$dirty` forwarded to a child composable); it would dangle → compile ICE — left native.",
        alsoWarn = true,
      )
    }

    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      remappedPure.forEach { +it }
      +irReturnUnit() // The FunctionN returns Any?; a Unit body yields Unit.
    }

    // The baseline's exact function type, `(a1..aN: Any?, Composer, Int[, Int]) -> Any?`:
    // `FunctionN+2` (single `changed`) or `FunctionN+3` (two `changed`, arity above 9), so the
    // IrFunctionExpression has the right function-class type (non-capturing, so a stable singleton:
    // the no-loop invariant). `blockFor`'s parameter is erased to `Any`, so its type cannot be
    // reused here.
    val changedArity = if (twoChanged) 3 else 2
    val baselineFnType: IrType = pluginContext.irBuiltIns.functionN(blockParams.size + changedArity).typeWith(
      buildList {
        repeat(blockParams.size) { add(anyNType) } // a1..aN : Any?
        add(composerHolder.type) // Composer
        add(pluginContext.irBuiltIns.intType) // changed : Int
        if (twoChanged) add(pluginContext.irBuiltIns.intType) // changed1 : Int (arity above 9)
        add(anyNType) // return : Any?
      },
    )
    val baselineExpr: IrFunctionExpression = IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = baselineFnType,
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )

    // Build the adapter call
    // `composableLambda($composer, FOO_KEY, true, blockFor(FOO_KEY, baseline))(p, $composer, 0)`.
    // `composableLambda` is the composer-explicit (non-`@Composable`) factory doing the
    // identity-stable remember and `_block` swap; it and `invoke` take the group composer.
    val builder = DeclarationIrBuilder(pluginContext, fn.symbol)

    // Read the group composer at the splice point. Valid in both shapes: the `startRestartGroup`
    // assignment at `startIdx` is kept, and the adapter call goes at `startIdx + 1`, so the holder
    // (local var or reassigned parameter) already holds the group composer.
    fun composerHolderGet(): IrExpression =
      IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, composerHolder.type, composerHolder.symbol)
    val blockForCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, blockForFn!!).apply {
      for ((i, p) in blockForFn.owner.parameters.withIndex()) {
        when {
          p.kind == IrParameterKind.DispatchReceiver -> arguments[i] = builder.irGetObject(hotSwanBlocksObject!!)
          p.name.asString() == PARAM_KEY -> arguments[i] = intConst(key)
          p.name.asString() == PARAM_BASELINE -> arguments[i] = baselineExpr
        }
      }
    }
    // composableLambda(composer, FOO_KEY, tracked = true, block): composer-explicit, not
    // @Composable.
    val rememberCall = IrCallImpl.fromSymbolOwner(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      composableLambdaFactoryFn!!,
    ).apply {
      for ((i, p) in composableLambdaFactoryFn.owner.parameters.withIndex()) {
        when {
          p.type.classFqName == COMPOSER_FQN -> arguments[i] = composerHolderGet()
          p.name.asString() == PARAM_KEY -> arguments[i] = intConst(key)
          p.name.asString() == PARAM_TRACKED -> arguments[i] = boolConst(true)
          p.name.asString() == PARAM_BLOCK -> arguments[i] = blockForCall
        }
      }
    }
    // ComposableLambda.invoke(p1..pN, c, changed): the receiver is the `composableLambda(...)`
    // result, then the N block parameters in order, the group composer, and the mask(s). A
    // defaulted parameter passes its resolved shadow local (written by the lifted default init
    // spliced just below), not the raw parameter, which only carries the ABI placeholder.
    val n = blockParams.size
    val invokeCall = IrCallImpl.fromSymbolOwner(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      invokeFn,
    ).apply {
      val params = invokeFn.owner.parameters
      val regular = params.filter { it.kind == IrParameterKind.Regular }
      for ((i, p) in params.withIndex()) {
        val ri = regular.indexOf(p)
        when {
          p.kind == IrParameterKind.DispatchReceiver -> arguments[i] = rememberCall
          ri in 0 until n -> // p_(ri+1): Any?, the resolved shadow local (defaulted) or the parameter
            arguments[i] = builder.irGet(origShadows[blockParams[ri].symbol] ?: blockParams[ri])
          ri == n -> arguments[i] = composerHolderGet() // c: Composer
          ri == n + 1 -> arguments[i] = intConst(0) // changed: Int
          ri == n + 2 -> arguments[i] = intConst(0) // changed1: Int (two-`changed` overload only)
        }
      }
    }

    // Arm the slot-table gate: `HotSwanBlocks.recordComposition(FOO_KEY, $composer)`, spliced first
    // in both splice shapes below so the runtime holds this composition's handle before anything
    // else in the shell runs. It must come after `statements[startIdx]` (the kept
    // `startRestartGroup` store), or the holder would still carry the parent composer, and it must
    // be in the shell, not the baseline lambda, which is swapped out on reload exactly when the
    // gate needs it. It opens no group. Emitted only when the symbol resolves, so an older runtime
    // keeps working with the gate unarmed.
    val recordCall: IrCall? = recordCompositionFn?.let { recordFn ->
      IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, recordFn).apply {
        for ((i, p) in recordFn.owner.parameters.withIndex()) {
          when {
            p.kind == IrParameterKind.DispatchReceiver -> arguments[i] = builder.irGetObject(hotSwanBlocksObject!!)
            p.name.asString() == PARAM_KEY -> arguments[i] = intConst(key)
            p.type.classFqName == COMPOSER_FQN -> arguments[i] = composerHolderGet()
          }
        }
      }
    }
    if (slottedRegion != null) {
      // ── Slotted-defaults splice: keep everything through `endDefaults()` intact and replace only
      //    the execute-branch statements after it (trace markers and user body) with the shell. The
      //    skip `WHEN` stays live, which is safe: an install bumps the key's generation, the
      //    restart re-invoke sets the force bit, and the shell re-runs. Every group before the
      //    splice point (the restart group open and the defaults group with its slots) stays in
      //    place, so no slot is re-keyed; the shell's groups take the position of the user body's
      //    first group. `RealComposeSlottedDefaultsAdapterTest` pins the kept region against the
      //    un-adapted lowering.
      val execStatements = slottedRegion.execBlock.statements
      while (execStatements.size > slottedRegion.endDefaultsIdx + 1) {
        execStatements.removeAt(slottedRegion.endDefaultsIdx + 1)
      }
      recordCall?.let { execStatements.add(it) }
      // The execute branch is a Unit-typed IrBlock whose value is its last statement; `invoke`
      // returns `Any?`, so coerce it to keep the block's type consistent (as the frontend would).
      execStatements.add(
        IrTypeOperatorCallImpl(
          SYNTHETIC_OFFSET,
          SYNTHETIC_OFFSET,
          pluginContext.irBuiltIns.unitType,
          IrTypeOperator.IMPLICIT_COERCION_TO_UNIT,
          pluginContext.irBuiltIns.unitType,
          invokeCall,
        ),
      )
    } else {
      // ── Splice: drop the restart group's inner statements (`$dirty` prologue and skip `WHEN`),
      //    keep the composer declaration and the restart-group envelope, and insert the adapter
      //    call, which then runs on every recomposition of the restart scope. Dropping the `$dirty`
      //    prologue keeps its `Composer.changed` slots out of the outer group
      //    (`ComposeMemoizationSlotCensusNativeTest.theHostLocatorReachesAnAdaptedCallee`); the
      //    memo predicates get their change tracking from [BaselineRemapper] inside the funKey
      //    group. ──
      repeat(endIdx - (startIdx + 1)) { statements.removeAt(startIdx + 1) }
      // (2) Move the default-init `WHEN`s into `fn` immediately before the invoke, where `$default`
      //     and the assignable source parameters are in scope, so the invoke reads resolved values.
      //     Every init here was proven composer-free by [touchesComposerOwnLevel] (the slot-writing
      //     shapes take [AdapterSkipReasonCode.SLOT_WRITING_DEFAULT] or
      //     [COMPOSABLE_DEFAULT_GROUP]), so the group and slot tree matches the non-defaulted path.
      var spliceAt = startIdx + 1
      recordCall?.let { statements.add(spliceAt++, it) }
      for (defaultInit in liftedDefaultInits) statements.add(spliceAt++, defaultInit)
      statements.add(spliceAt, invokeCall)
    }

    // Record the extracted baseline so a reload delta build can re-parent it into its install
    // entry. Only recorded here, for a composable whose adaptation completed, so the list never
    // offers a body for a key without a `blockFor` site. `lambdaFn` is the lambda spliced above,
    // just proven self-contained by guard (3), which is what makes a deep copy valid under a
    // different parent. See [AdaptedBaseline].
    baselines += AdaptedBaseline(
      fn = fn,
      subjectKey = composableFunKeyString(fqName, fn),
      funKey = key,
      valueParamCount = blockParams.size,
      twoChanged = twoChanged,
      lambdaFn = lambdaFn,
      lambdaType = baselineFnType,
    )
    info("generated reloadable adapter for `$fqName` (funKey=$key)")
    return true
  }

  /**
   * The value-composable adapter. A value-returning `@Composable` is not restartable (its
   * invalidation rides the caller's scope), so instead of a shell the lowered body stays in place
   * as the fallback, bracketed in a funKey-keyed replace group with a consult prologue:
   *
   * ```
   * $composer.startReplaceGroup(FUN_KEY)              // the group the slot gate scopes to
   * HotSwanBlocks.recordComposition(FUN_KEY, $composer)
   * val r = HotSwanBlocks.consultValue(FUN_KEY, arrayOf(p1..pN), $composer)
   * if (r != null) { val v = r[0] as T; $composer.endReplaceGroup(); return v }  // interpreted
   * <original body, every `return x` rewritten to
   *  `{ val v = x; $composer.endReplaceGroup(); return v }`>
   * ```
   *
   * `consultValue` is compiled runtime code, so no `FunctionN.invoke` is resolved in injected IR
   * (fragile on Kotlin/Native). The group is required: `SlotKeyDiffer.captureForKey` matches groups
   * by funKey, and without one the slot gate would accept every push unchecked (see
   * [VALUE_PROLOGUE_ADMISSION_ENABLED]).
   *
   * An unbalanced composer crashes, so the group is closed on every exit and the rewrite is refused
   * unless every exit can be closed: every `IrReturn` targeting `fn` (including non-local returns
   * from inline lambdas) gets the close; a body with no such return, or a `Nothing`-valued return,
   * is declined. A `throw` escapes unclosed, exactly as in Compose's own multi-return lowering
   * (`RealComposeValueGroupBracketTest`); Compose tears the composer down on a composition throw.
   *
   * Also declined: defaults that are not a leading run ([valueDefaultPrefixLength]), more than
   * [DeltaInstallEntryInjector.MAX_CONSULT_PARAMS] parameters, `@ReadOnlyComposable` and `inline`.
   */
  private fun tryTransformValue(fn: IrSimpleFunction, candidate: Boolean): Boolean {
    if (!valueAdmissionEnabled()) {
      // The subject-level reason outranks every bound below (as with the producer's
      // `NON_UNIT_SUBJECT`): with the admission off, "returns a value" is the whole cause.
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.NON_UNIT_RETURN,
        "returns `${fn.returnType.classFqName?.asString() ?: fn.returnType}`, not Unit, and the " +
          "value-prologue adapter is switched OFF for this compile (see " +
          "`VALUE_PROLOGUE_ADMISSION_ENABLED`, which SHIPS on). Left native, so this composable reloads " +
          "via the full warm-restart path instead.",
      )
    }
    if (consultValueFn == null || hotSwanBlocksObject == null) {
      // Older runtime without `consultValue`: the decline is still reported, so the histogram keeps
      // the value-composable population.
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.NON_UNIT_RETURN,
        "returns `${fn.returnType.classFqName?.asString() ?: fn.returnType}`, not Unit, and the " +
          "runtime's `consultValue` is absent from the classpath (older runtime) — left native.",
      )
    }
    // Both prerequisites decline rather than degrade: without `startReplaceGroup` /
    // `endReplaceGroup` the bracket cannot be emitted (half a bracket crashes), and without
    // `recordComposition` the gate would look armed but capture nothing, which for the value shape
    // is the problem being fixed.
    val startGroupFn = startReplaceGroupFn ?: return decline(
      fn, candidate, AdapterSkipReasonCode.NON_UNIT_RETURN, BRACKET_UNRESOLVED_DETAIL,
    )
    val endGroupFn = endReplaceGroupFn ?: return decline(
      fn, candidate, AdapterSkipReasonCode.NON_UNIT_RETURN, BRACKET_UNRESOLVED_DETAIL,
    )
    val recordFn = recordCompositionFn ?: return decline(
      fn, candidate, AdapterSkipReasonCode.NON_UNIT_RETURN,
      "returns a value, and the runtime's `HotSwanBlocks.recordComposition` is absent from the classpath " +
        "(older runtime). The value adapter's group could then be opened but never RECORDED, so `install` " +
        "would capture no baseline and the slot gate would stay vacuous while looking armed — the exact " +
        "state this adapter's kill switch exists to prevent — left native.",
    )
    val body = fn.body as? IrBlockBody
      ?: return decline(
        fn, candidate, AdapterSkipReasonCode.NO_BLOCK_BODY,
        "has no block body (expression-bodied after lowering / abstract / expect) — left native.",
      )
    if (!blanket) {
      if (fn.annotationsCompat.none { it.type.classFqName == RELOADABLE_FQN }) return false
    } else if (fn.annotationsCompat.any { it.type.classFqName == COMPOSABLE_THUNK_FQN }) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.EXIT_THUNK_TARGET,
        "is a `@ComposableThunk` EXIT target (owned by the thunk injector) — left native.",
      )
    }
    val fqName = fn.fqNameWhenAvailable?.asString()
      ?: return decline(
        fn, candidate, AdapterSkipReasonCode.NO_FQ_NAME,
        "has no resolvable fully-qualified name, so no stable funKey can be formed — left native.",
      )
    val composerParam = fn.parameters.firstOrNull {
      it.kind != IrParameterKind.DispatchReceiver && it.type.classFqName == COMPOSER_FQN
    } ?: return decline(
      fn, candidate, AdapterSkipReasonCode.NOT_COMPOSE_LOWERED,
      "`$fqName` has no `Composer` parameter — not Compose-lowered when this pass ran — left native.",
    )
    // Receiver admission, the value-path counterpart of the Unit shell's: same funKey argument,
    // same receiver threading. A dispatch receiver is simpler here because this path does not
    // extract the body: the lowered body stays in `fn` behind the consult prologue, so `this` is in
    // scope for every native execution. An extension or context receiver rides the consult
    // arguments like a source parameter, because [hotswanBlockParams] is what the prologue packs.
    // The only copy is the best-effort delta baseline ([valueBaselineOf]), which applies guard (3)
    // itself and degrades to a recorded miss (adapter still generated) rather than a decline.
    val nonRegular = fn.parameters.filter { it.kind != IrParameterKind.Regular }
    if (!receiverAdmissionEnabled() && nonRegular.isNotEmpty()) {
      // The behaviour without receiver admission, behind [RECEIVER_ADMISSION_ENABLED].
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` is a member/extension/context VALUE @Composable — the prologue would not carry the " +
          "receiver into the interpreted block\'s param space — left native.",
      )
    }
    val receiverParams = fn.hotswanReceiverParams()
    if (!receiverKeyAdmissionEnabled() && receiverParams.isNotEmpty()) {
      // The behaviour without receiver-key admission, behind [RECEIVER_KEY_ADMISSION_ENABLED].
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` is an extension/context VALUE @Composable; the funKey signature carries only the " +
          "REGULAR value params, so its key would collide with a same-named top-level composable in the " +
          "same package — left native.",
      )
    }
    val dispatchReceivers = nonRegular.filter { it.kind == IrParameterKind.DispatchReceiver }
    if (dispatchReceivers.size > 1 || nonRegular.size != dispatchReceivers.size + receiverParams.size) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` is a VALUE @Composable with ${nonRegular.size} non-regular parameters, which is not a " +
          "shape this pass models — left native.",
      )
    }
    val dispatchReceiver = dispatchReceivers.singleOrNull()
    if (dispatchReceiver != null && addressableReceiverClassOf(dispatchReceiver) == null) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` is a VALUE @Composable on an anonymous or local class, whose fq-name does not uniquely " +
          "identify it within its file, so no collision-free funKey can be formed — left native.",
      )
    }
    receiverParams.firstOrNull { !receiverKeyTokenIsAddressable(it) }?.let { unaddressable ->
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.RECEIVER_CAPTURE,
        "`$fqName` is a VALUE @Composable with a receiver (`${unaddressable.name.asString()}`) whose type " +
          "renders no identifying funKey token, so no collision-free funKey can be formed — left native.",
      )
    }
    // The prologue is spliced at statement 0 by default, where
    // `consultValue(FUN_KEY, arrayOf(p1..pN), $composer)` would pack the ABI placeholders instead
    // of the values the `$default`-guarded inits are about to write. A body whose defaults form a
    // leading contiguous run gets the prologue after them, so it reads the resolved values; other
    // bodies with defaults are declined. Composer-touching defaults are fine here because nothing
    // is moved. See [valueDefaultPrefixLength].
    val valueDefaultPrefix: Int =
      fn.parameters.firstOrNull { it.name.asString() == PARAM_DEFAULT }?.let { dp ->
        valueDefaultPrefixLength(body, dp.symbol) ?: return decline(
          fn,
          candidate,
          AdapterSkipReasonCode.NON_UNIT_RETURN,
          "`$fqName` is a VALUE composable with a `\$default` synthetic whose defaults do not isolate as a " +
            "leading contiguous run — splicing the prologue after them would swallow a user statement, which " +
            "would then run twice: once compiled and once against the op-stream — left native.",
        )
      } ?: 0
    val blockParams = fn.hotswanBlockParams()
    // One constant shared with the delta side: both bounds exist because
    // `HotSwanBlocks.consultValue` casts arities 0..N and answers `null` above them, so a subject
    // beyond it would never run its installed body. `RealComposeValueDeltaBaselineTest` pins the
    // constant against the runtime.
    if (blockParams.size > DeltaInstallEntryInjector.MAX_CONSULT_PARAMS) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.NON_UNIT_RETURN,
        "`$fqName` has ${blockParams.size} source value params — beyond the `consultValue` band " +
          "(0..${DeltaInstallEntryInjector.MAX_CONSULT_PARAMS}) — left native.",
      )
    }
    // ── The two shapes Compose keeps groupless on purpose ──
    // `@ReadOnlyComposable` is the contract `CompositionLocal.current` compiles to: Compose emits
    // no group and relies on that. `inline` bodies are copied into every call site, so the bracket
    // would open one group per site in the caller's slot run and the funKey would key several
    // unrelated positions. Both decline.
    if (fn.annotationsCompat.any { it.type.classFqName == READ_ONLY_COMPOSABLE_FQN }) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.NON_UNIT_RETURN,
        "`$fqName` is a `@ReadOnlyComposable` value composable — Compose deliberately emits NO group for " +
          "that shape (it is what `CompositionLocal.current` lowers to), and the value adapter's gate " +
          "requires opening one — left native.",
      )
    }
    if (fn.isInline) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.NON_UNIT_RETURN,
        "`$fqName` is an INLINE value @Composable — its body is copied into every call site, so the " +
          "adapter's funKey-keyed group would be opened once per SITE inside the caller's own slot run " +
          "instead of once around one reloadable body — left native.",
      )
    }
    // ── Pre-flight: open a group only if every exit can be closed ──
    // Done before anything is spliced, so a refusal leaves the body untouched. See the KDoc for the
    // exit enumeration and why `throw` is the one exposure kept (as in Compose).
    val ownReturns = collectOwnReturns(body, fn)
    if (ownReturns.isEmpty()) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.NON_UNIT_RETURN,
        "`$fqName`'s lowered body contains no `return` targeting it (it can only exit by throwing), so the " +
          "adapter's group would be opened and never closed — an unbalanced composer is a hard crash, not " +
          "a stale screen — left native.",
      )
    }
    if (ownReturns.any { it.value.type.isNothing() }) {
      return decline(
        fn,
        candidate,
        AdapterSkipReasonCode.NON_UNIT_RETURN,
        "`$fqName` has a `return` whose value is of type `Nothing` (`return TODO()` / `return error(…)`), " +
          "so the group close emitted after it would be unreachable and \"closed on every exit\" would " +
          "silently stop being true — left native.",
      )
    }
    val key = composableFunKey(fqName, fn)
    // ── The delta baseline, lifted before any prologue statement exists ──
    // From the next statement on, `body` acquires the consult temporary, the null guard, the
    // rewritten returns and the group bracket. A copy taken after any of those would carry a
    // `consultValue` into the installed body (which would then consult itself) and a second
    // `startReplaceGroup` / `endReplaceGroup` pair inside the group the prologue opened. Taken
    // here, the copy is the composable's own Compose lowering, which is what the compiled fallback
    // runs. Every decline has already happened, so an unused lift costs nothing.
    val valueBaseline =
      valueBaselineOf(fn, fqName, key, blockParams, body, composerParam, dispatchReceiver)
    val builder = DeclarationIrBuilder(pluginContext, fn.symbol)
    val anyNType = pluginContext.irBuiltIns.anyNType

    // ── The bracket's call factories ──
    // Factories, not values: an IR node may appear in only one place, and `endReplaceGroup()` is
    // emitted once per exit. All bind the composer to `composerParam`: a value composable is not
    // restartable, so Compose never reassigns `$composer` for it (no `startRestartGroup` store),
    // and `startReplaceGroup` returns Unit rather than a new composer.
    fun startGroupCall(): IrCall = IrCallImpl.fromSymbolOwner(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      startGroupFn,
    ).apply {
      for ((i, p) in startGroupFn.owner.parameters.withIndex()) {
        arguments[i] =
          if (p.kind == IrParameterKind.DispatchReceiver) builder.irGet(composerParam) else intConst(key)
      }
    }
    fun endGroupCall(): IrCall = IrCallImpl.fromSymbolOwner(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      endGroupFn,
    ).apply {
      for ((i, p) in endGroupFn.owner.parameters.withIndex()) {
        if (p.kind == IrParameterKind.DispatchReceiver) arguments[i] = builder.irGet(composerParam)
      }
    }

    // The Unit shell's arming call (see [recordCompositionFn]), with the composer bound to the
    // value function's own `Composer` parameter instead of the shell's group-composer holder.
    fun recordCall(): IrCall = IrCallImpl.fromSymbolOwner(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      recordFn,
    ).apply {
      for ((i, p) in recordFn.owner.parameters.withIndex()) {
        when {
          p.kind == IrParameterKind.DispatchReceiver -> arguments[i] = builder.irGetObject(hotSwanBlocksObject)
          p.name.asString() == PARAM_KEY -> arguments[i] = intConst(key)
          p.type.classFqName == COMPOSER_FQN -> arguments[i] = builder.irGet(composerParam)
        }
      }
    }

    val consultCall = IrCallImpl.fromSymbolOwner(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      consultValueFn,
    ).apply {
      for ((i, p) in consultValueFn.owner.parameters.withIndex()) {
        when {
          p.kind == IrParameterKind.DispatchReceiver -> arguments[i] = builder.irGetObject(hotSwanBlocksObject)
          p.name.asString() == PARAM_KEY -> arguments[i] = intConst(key)
          p.name.asString() == "args" -> arguments[i] = IrCallImpl.fromSymbolOwner(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, arrayOfFn,
          ).apply {
            typeArguments[0] = anyNType
            val varargIndex = arrayOfFn.owner.parameters.indexOfFirst { it.kind == IrParameterKind.Regular }
            arguments[varargIndex] = IrVarargImpl(
              SYNTHETIC_OFFSET, SYNTHETIC_OFFSET,
              pluginContext.irBuiltIns.arrayClass.typeWith(anyNType),
              anyNType,
              // `origShadows[p] ?: p`, the rule the Unit invoke uses: with a `$default` prefix the
              // parameter still holds the ABI placeholder, and the resolved value lives in the
              // shadow local the prefix declared.
              blockParams.map { p ->
                val shadow = shadowLocalFor(body.statements.take(valueDefaultPrefix), p.symbol)
                builder.irGet(shadow ?: p)
              },
            )
          }
          p.name.asString() == "c" -> arguments[i] = builder.irGet(composerParam)
        }
      }
    }
    val tmp = IrVariableImpl(
      SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
      IrVariableSymbolImpl(), Name.identifier("hotswanConsult"), consultValueFn.owner.returnType,
      isVar = false, isConst = false, isLateinit = false,
    ).apply {
      initializer = consultCall
      parent = fn
    }
    // r[0] as T: Array.get(0) on the non-null tmp, cast to the declared return type.

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    val arrayGetFn = pluginContext.irBuiltIns.arrayClass.owner.functions.first { it.name.asString() == "get" }
    val getCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, arrayGetFn.symbol).apply {
      for ((i, p) in arrayGetFn.parameters.withIndex()) {
        when (p.kind) {
          IrParameterKind.DispatchReceiver -> arguments[i] = IrTypeOperatorCallImpl(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET,
            pluginContext.irBuiltIns.arrayClass.typeWith(anyNType),
            IrTypeOperator.IMPLICIT_CAST,
            pluginContext.irBuiltIns.arrayClass.typeWith(anyNType),
            builder.irGet(tmp),
          )
          else -> arguments[i] = intConst(0)
        }
      }
    }
    val cast = castSkippingFunctionArityProbe(
      getCall,
      fn.returnType,
      pluginContext.irBuiltIns.anyType,
      pluginContext.platform.isJvm(),
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
    )
    // `if (tmp == null) Unit else return (tmp[0] as T)`; irIfThenElse avoids the version-dependent
    // irNot helper. The else-branch return is the interpreted path. It is emitted as a plain return
    // and closed by the same transform that closes the native ones (below), so one mechanism owns
    // "every exit closes the group" and the interpreted arm cannot be forgotten.
    val guard = builder.irIfThenElse(
      pluginContext.irBuiltIns.unitType,
      builder.irEqualsNull(builder.irGet(tmp)),
      builder.irUnit(),
      builder.irReturn(cast),
    )
    // After the `$default` prefix, not at 0: the consult must read the resolved shadow locals. The
    // group open below goes to 0/1, so the final order is
    // `[startGroup, record, <default prefix>, tmp, guard, ...body]`: the group opens first, the
    // gate is armed before anything is consulted, and the consult packs values rather than
    // placeholders.
    body.statements.add(valueDefaultPrefix, tmp)
    body.statements.add(valueDefaultPrefix + 1, guard)

    // ── (1) Close the group on every exit ──
    // `return x` becomes `return { val v = x; $composer.endReplaceGroup(); v }`, so `x` (which may
    // call composables) still runs inside the group. Where Compose already closed its own group
    // before a return, ours follows it, so the brackets nest.
    var closedExits = 0
    val closer = object : IrElementTransformerVoid() {
      /** The declaration a temporary created at the current position belongs to (lambda-aware). */
      private val declParents = ArrayDeque<IrDeclarationParent>().apply { addLast(fn) }

      override fun visitFunction(declaration: IrFunction): IrStatement {
        declParents.addLast(declaration)
        try {
          return super.visitFunction(declaration)
        } finally {
          declParents.removeLast()
        }
      }

      override fun visitReturn(expression: IrReturn): IrExpression {
        val t = super.visitReturn(expression) as IrReturn
        // A nested lambda's own `return@label` targets that lambda and is not an exit of `fn`; a
        // non-local return out of an inline lambda targets `fn` and closes the group on its way
        // out.
        if (t.returnTargetSymbol != fn.symbol) return t
        val held = IrVariableImpl(
          t.startOffset, t.endOffset, IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
          IrVariableSymbolImpl(), Name.identifier("hotswanReturn"), t.value.type,
          isVar = false, isConst = false, isLateinit = false,
        ).apply {
          initializer = t.value
          // The enclosing declaration at this position, not `fn`: a non-local return's temporary
          // lives inside the inline lambda, and a wrong `parent` is invalid IR.
          parent = declParents.last()
        }
        closedExits++
        return IrReturnImpl(
          t.startOffset,
          t.endOffset,
          t.type,
          fn.symbol,
          IrBlockImpl(
            t.startOffset,
            t.endOffset,
            t.value.type,
            null,
            listOf(
              held,
              endGroupCall(),
              IrGetValueImpl(t.startOffset, t.endOffset, held.type, held.symbol),
            ),
          ),
        )
      }
    }
    body.transformChildren(closer, null)
    // The pre-flight found `ownReturns`, and the splice added exactly one more (the interpreted
    // arm). A mismatch would mean the transform missed an exit the read-only walk saw, so the body
    // could ship with an unclosed group; fail the build rather than the device. Unreachable by
    // construction (both walks are the standard IR child traversal), but the failure would be a
    // crash in the user's app.
    check(closedExits == ownReturns.size + 1) {
      "[HotSwan v2] value-adapter group balance check failed for `$fqName`: closed $closedExits exit(s), " +
        "expected ${ownReturns.size + 1}. Refusing to emit a body whose composer group may not be closed."
    }

    // ── (2) Open the group and arm the gate inside it ──
    // Statements 0 and 1, before the consult: `recordComposition` must hand the runtime this
    // composition's handle before anything is consulted for this key, and the compiled and
    // interpreted bodies must sit inside the same group or the gate's baseline and reload are not
    // comparable. Neither call writes a slot (`recordComposition` is a property read plus, only
    // when a gate is pending, a `recordSideEffect`), so the group's own slots are exactly what the
    // value body writes.
    body.statements.add(0, startGroupCall())
    body.statements.add(1, recordCall())
    // Recorded only here, as in the Unit shell: a baseline may only be offered for a composable
    // whose adaptation completed, or a delta could install a body at a funKey the running image
    // never consults.
    valueBaseline?.let { baselines += it }
    info(
      "generated VALUE-prologue adapter for `$fqName` (funKey=$key" +
        if (valueBaseline == null) ", no delta baseline)" else ")",
    )
    return true
  }

  /**
   * The value composable's delta baseline, in the Unit shell's lambda shape, lifted by copying the
   * whole (unspliced) body; its `return`s are re-targeted by [BaselineRemapper.visitReturn].
   * `consultValue` passes `changed = 0`, so a `Composer.cache` predicate reading `$changed` in a
   * delta-carried value body is `false`. Returns null, recording why in [valueBaselineRefusals],
   * when the lift fails; the composable stays adapted.
   */
  private fun valueBaselineOf(
    fn: IrSimpleFunction,
    fqName: String,
    key: Int,
    blockParams: List<IrValueParameter>,
    body: IrBlockBody,
    composerParam: IrValueParameter,
    /** The composable's `this`, or null when it is top-level; see [dispatchObjectOf]. */
    dispatchReceiver: IrValueParameter?,
  ): AdaptedBaseline? {
    val subjectKey = composableFunKeyString(fqName, fn)
    fun miss(reason: String): AdaptedBaseline? {
      valueBaselineMisses[subjectKey] = reason
      return null
    }
    val anyNType = pluginContext.irBuiltIns.anyNType
    val lambdaFn = pluginContext.irFactory.buildFun {
      startOffset = SYNTHETIC_OFFSET
      endOffset = SYNTHETIC_OFFSET
      name = Name.special("<anonymous>")
      visibility = DescriptorVisibilities.LOCAL
      returnType = anyNType
      origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
    }
    lambdaFn.parent = fn
    val aParams = blockParams.indices.map { idx ->
      lambdaFn.addValueParameter {
        name = Name.identifier("a${idx + 1}")
        type = anyNType
      }
    }
    // Assignable, as in the Unit shell: an `IrSetValue` needs an assignable target. A value
    // composable's lowering does not reassign `$composer`, so this is defensive.
    val cParam = lambdaFn.addValueParameter {
      name = Name.identifier("c")
      type = composerParam.type
      isAssignable = true
    }
    val changedLambdaParam = lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = pluginContext.irBuiltIns.intType
    }
    val bodyCopy = body.deepCopyWithSymbols(lambdaFn) as IrBlockBody
    val remapper = BaselineRemapper(
      // `$composer` is a parameter of `fn`, declared outside the copied subtree, so the copy keeps
      // the external reference and the original declaration is the copy's holder (the
      // reassigned-parameter case of the Unit shell's `composerHolderCopy`).
      srcComposerHolder = composerParam,
      srcValueParams = blockParams,
      srcChanged = fn.parameters.firstOrNull { it.name.asString() == PARAM_CHANGED },
      srcChanged1 = fn.parameters.firstOrNull { it.name.asString() == PARAM_CHANGED1 },
      srcDirty = null,
      srcDirty1 = null,
      srcShadows = emptyMap(),
      srcDispatchReceiver = dispatchReceiver,
      dstDispatchObject = dispatchReceiver?.let { dispatchObjectOf(it) },
      srcParamChangedCalls = emptyMap(),
      dstComposer = cParam,
      dstValueParams = aParams,
      dstChanged = changedLambdaParam,
      dstChanged1 = null,
      srcFn = fn,
      dstFn = lambdaFn,
      memoSalt = memoSaltFor(bodyCopy.statements),
      delegates = LambdaCaptures.delegatesIn(bodyCopy.statements),
    )
    val remapped = bodyCopy.statements.map { it.transform(remapper, null) as IrStatement }
    // ── Guard (3), as in the Unit shell ──
    // A remaining reference to anything outside the lambda would dangle once
    // `DeltaInstallEntryInjector` re-parents the copy. `srcChanged1` is mapped to nothing (a value
    // composable has at most 6 parameters, so Compose emits no second mask); if one appeared it
    // would be caught here.
    val boundSymbols = buildSet {
      aParams.forEach { add(it.symbol) }
      add(cParam.symbol)
      add(changedLambdaParam.symbol)
    }
    if (referencesForeignValues(remapped, boundSymbols)) {
      return miss(
        "its lowered body reads a value the lift cannot remap onto the block's own parameters, so the " +
          "copy would dangle into `$fqName` once it is re-parented into the delta entry.",
      )
    }
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      remapped.forEach { +it }
    }
    val lambdaType: IrType = pluginContext.irBuiltIns.functionN(blockParams.size + 2).typeWith(
      buildList {
        repeat(blockParams.size) { add(anyNType) } // a1..aN : Any?
        add(composerParam.type) // Composer
        add(pluginContext.irBuiltIns.intType) // changed : Int
        add(anyNType) // return : Any?, boxed by the backend and unboxed by the prologue's cast
      },
    )
    return AdaptedBaseline(
      fn = fn,
      subjectKey = subjectKey,
      funKey = key,
      valueParamCount = blockParams.size,
      // A value baseline is single-`changed`: `consultValue` casts only that shape, and the arity
      // bound (0..6) is far below the 10 at which Compose adds a second mask.
      twoChanged = false,
      lambdaFn = lambdaFn,
      lambdaType = lambdaType,
      valuePath = true,
    )
  }

  /**
   * Every `IrReturn` in [body] whose target is [fn]: the complete set of normal exits of a value
   * composable's lowered body, read-only, so [tryTransformValue] can refuse before touching
   * anything. Includes non-local returns out of inline lambdas (real exits of [fn]) and excludes a
   * nested lambda's own `return@label`. Kotlin's definite-return analysis guarantees a
   * value-returning block body has no fall-through, so this set plus `throw` is exhaustive.
   */
  private fun collectOwnReturns(body: IrBlockBody, fn: IrSimpleFunction): List<IrReturn> {
    val found = mutableListOf<IrReturn>()
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        element.acceptChildrenVoid(this)
      }

      override fun visitReturn(expression: IrReturn) {
        if (expression.returnTargetSymbol == fn.symbol) found += expression
        expression.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * Rewrites each early exit in the relocated region of [bodyCopy] down to its `return`
   * (re-targeted to the lambda later), removing its `endRestartGroup` close and trace end, since
   * the splice emits the one close after the invoke. Other group ends on the exit path stay.
   * Returns false (the caller declines) for exits using `endToMarker` or whose close cannot be
   * separated or survives.
   */
  private fun stripEarlyExitCleanups(bodyCopy: IrBlockBody, startIdx: Int, endIdx: Int, fn: IrSimpleFunction): Boolean {
    val region = bodyCopy.statements.subList(startIdx + 1, endIdx)
    var unmodelled = false
    fun isExitContainer(statements: List<IrStatement>) =
      statements.any { it is IrReturn && it.returnTargetSymbol == fn.symbol }
    fun strip(statements: MutableList<IrStatement>) {
      // `endToMarker` unwinds to a marker `fn` captured before the relocated region, past the
      // baseline lambda's own group.
      if (statements.any { containsCallOwnLevel(it, END_TO_MARKER) }) unmodelled = true
      val iterator = statements.listIterator()
      while (iterator.hasNext()) {
        val stmt = iterator.next()
        val close = containsCallOwnLevel(stmt, END_RESTART_GROUP)
        when {
          // Compose puts the end calls of every scope an exit leaves in one composite (a `key`'s
          // `endMovableGroup` beside the restart close): descend and keep the others, which
          // removing the composite would leave open on this path.
          close && OTHER_GROUP_ENDS.any { containsCallOwnLevel(stmt, it) } ->
            if (stmt is IrContainerExpression) strip(stmt.statements) else unmodelled = true
          close -> iterator.remove()
          stmt is IrWhen && containsCallOwnLevel(stmt, IS_TRACE_IN_PROGRESS) -> iterator.remove()
        }
      }
    }
    for (stmt in region) {
      stmt.acceptVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
          if (element is IrFunction) return // A nested lambda or local fun is a different function.
          element.acceptChildrenVoid(this)
          if (element is IrContainerExpression && isExitContainer(element.statements)) strip(element.statements)
        }
      })
    }
    return !unmodelled && region.none { containsCallOwnLevel(it, END_RESTART_GROUP) }
  }

  /** True iff [element] holds a `return` to [fn] inside a nested function (a non-local return). */
  private fun returnsToFnFromNestedFunction(element: IrElement, fn: IrSimpleFunction): Boolean {
    var found = false
    var depth = 0
    element.acceptVoid(object : IrVisitorVoid() {
      override fun visitElement(e: IrElement) {
        if (found) return
        if (e is IrReturn && depth > 0 && e.returnTargetSymbol == fn.symbol) {
          found = true
          return
        }
        if (e is IrFunction) depth++
        e.acceptChildrenVoid(this)
        if (e is IrFunction) depth--
      }
    })
    return found
  }

  /**
   * Isolates the pure user body from the deep-copied lowered body: the execute branch of the
   * `if ($composer.shouldExecute(...)) { ... } else { skipToGroupEnd() }` `WHEN` for a skippable
   * composable, or the inter-envelope slice for a non-skippable one. Compose `traceEventStart` /
   * `traceEventEnd` markers (`if (isTraceInProgress()) ...`) are stripped.
   */
  private fun extractPureUserBody(
    bodyCopy: IrBlockBody,
    startIdx: Int,
    endIdx: Int,
    defaultParamSymbol: IrValueSymbol?,
  ): List<IrStatement>? {
    val raw = rawExecutedBranch(bodyCopy, startIdx, endIdx) ?: return null
    // Strip Compose's trace markers and the default inits the splice moved into `fn` (same
    // [isDefaultInit] as the lift). Own-level, so a user `if` containing a composable lambda (which
    // has its own trace marker) is not mistaken for one.
    return raw.filterNot { stmt ->
      (stmt is IrWhen && containsCallOwnLevel(stmt, IS_TRACE_IN_PROGRESS)) ||
        (defaultParamSymbol != null && isDefaultInit(stmt, defaultParamSymbol))
    }
  }

  /**
   * The executed-branch statements of [body]: the skip `WHEN`'s execute branch, or the
   * inter-envelope slice for a non-skippable body. Returned live, so the `$default` lift can move
   * the original nodes. Both `skipToGroupEnd` probes are own-level, because a capturing
   * `@Composable` lambda argument carries its own skip envelope inside this body's subtree.
   */
  private fun rawExecutedBranch(body: IrBlockBody, startIdx: Int, endIdx: Int): List<IrStatement>? {
    val skipWhen = body.statements.firstOrNull {
      it is IrWhen && containsCallOwnLevel(it, SKIP_TO_GROUP_END)
    } as? IrWhen
    return if (skipWhen != null) {
      // The execute branch is the one that does NOT itself call skipToGroupEnd.
      val exec = skipWhen.branches.firstOrNull { !containsCallOwnLevel(it.result, SKIP_TO_GROUP_END) }?.result
        ?: return null
      (exec as? IrContainerExpression)?.statements?.toList() ?: listOf(exec)
    } else {
      // Non-skippable: the body is the inter-envelope slice (startIdx points at the
      // startRestartGroup statement and endIdx at endRestartGroup, so both are excluded).
      if (endIdx <= startIdx + 1) return null
      body.statements.subList(startIdx + 1, endIdx).toList()
    }
  }

  /**
   * A kept defaults prefix: [execBlock]'s statements `[0..endDefaultsIdx]` stay intact and the rest
   * is replaced by the shell.
   */
  private class SlottedDefaultsRegion(
    val execBlock: IrContainerExpression,
    val endDefaultsIdx: Int,
  )

  /**
   * Isolates the slotted-defaults region: the skip `WHEN`'s execute branch must open with the
   * defaults-group open ([isDefaultsGroupOpen]), contain exactly one bare `endDefaults()` and no
   * other own-level `startDefaults` / `endDefaults`, and the other branch must be the skip arm.
   * Keeping `[0..endDefaultsIdx]` then keeps exactly the defaults machinery and no user statement
   * (which would otherwise run twice, compiled and interpreted).
   * `RealComposeSlottedDefaultsAdapterTest` covers the shape. Null otherwise; the caller then
   * declines with COMPOSABLE_DEFAULT_GROUP.
   */
  private fun slottedDefaultsRegionOf(body: IrBlockBody, startIdx: Int, endIdx: Int): SlottedDefaultsRegion? {
    val skipWhenIdx = body.statements.indexOfFirst { it is IrWhen && containsCallOwnLevel(it, SKIP_TO_GROUP_END) }
    if (skipWhenIdx <= startIdx || skipWhenIdx >= endIdx) return null
    val skipWhen = body.statements[skipWhenIdx] as IrWhen
    if (skipWhen.branches.size != 2) return null
    val execBranch = skipWhen.branches.singleOrNull { containsCallOwnLevel(it.result, START_DEFAULTS) }
      ?: return null
    val skipBranch = skipWhen.branches.single { it !== execBranch }
    if (!containsCallOwnLevel(skipBranch.result, SKIP_TO_GROUP_END)) return null
    val exec = execBranch.result as? IrContainerExpression ?: return null
    val stmts = exec.statements
    if (stmts.isEmpty() || !isDefaultsGroupOpen(stmts[0])) return null
    val endDefaultsIdx = stmts.indices.firstOrNull { isBareComposerCall(stmts[it], END_DEFAULTS) }
      ?: return null
    for (i in stmts.indices) {
      if (i == 0 || i == endDefaultsIdx) continue
      if (containsCallOwnLevel(stmts[i], START_DEFAULTS) || containsCallOwnLevel(stmts[i], END_DEFAULTS)) {
        return null
      }
    }
    return SlottedDefaultsRegion(exec, endDefaultsIdx)
  }

  /**
   * The ungrouped counterpart of [slottedDefaultsRegionOf], for `remember`-valued defaults: Compose
   * lowers those to `$composer.cache(false) { ... }` at the top of the execute branch with no
   * `startDefaults()` group, so the prefix is kept in place and the shell spliced after it. The
   * prefix must be leading and contain every default init, or a user statement between them would
   * run twice. Null when there is no skip envelope, no such prefix, or nothing in it touches the
   * composer (the static lift handles that).
   */
  private fun ungroupedSlotWritingRegionOf(
    body: IrBlockBody,
    startIdx: Int,
    endIdx: Int,
    defaultParamSymbol: IrValueSymbol,
  ): SlottedDefaultsRegion? {
    val skipWhenIdx = body.statements.indexOfFirst { it is IrWhen && containsCallOwnLevel(it, SKIP_TO_GROUP_END) }
    if (skipWhenIdx <= startIdx || skipWhenIdx >= endIdx) return null
    val skipWhen = body.statements[skipWhenIdx] as IrWhen
    if (skipWhen.branches.size != 2) return null
    val execBranch = skipWhen.branches.firstOrNull { !containsCallOwnLevel(it.result, SKIP_TO_GROUP_END) }
      ?: return null
    val exec = execBranch.result as? IrContainerExpression ?: return null
    val stmts = exec.statements
    val leading = stmts.takeWhile { isDefaultInit(it, defaultParamSymbol) }
    if (leading.isEmpty()) return null
    // Every default init must be inside the leading run; see the double-execution note above.
    if (stmts.drop(leading.size).any { isDefaultInit(it, defaultParamSymbol) }) return null
    // Nothing composer-touching: the ordinary static lift's shape, left to that path.
    if (leading.none { touchesComposerOwnLevel(it) }) return null
    return SlottedDefaultsRegion(exec, leading.size - 1)
  }

  /** True iff [stmt] is (not merely contains) a call whose callee simple name is [name]. */
  private fun isBareComposerCall(stmt: IrStatement, name: String): Boolean =
    stmt is IrCall && stmt.symbol.owner.name.asString() == name

  /**
   * True iff [stmt] opens the defaults group: a bare `startDefaults()`, or the source-information
   * wrapper `BLOCK { startDefaults(); sourceInformation(...) }` containing nothing but bare
   * `sourceInformation` calls, so no user statement can hide in the kept region.
   */
  private fun isDefaultsGroupOpen(stmt: IrStatement): Boolean {
    if (isBareComposerCall(stmt, START_DEFAULTS)) return true
    if (stmt !is IrContainerExpression || stmt.statements.isEmpty()) return false
    if (!isBareComposerCall(stmt.statements[0], START_DEFAULTS)) return false
    return stmt.statements.drop(1).all { isBareComposerCall(it, SOURCE_INFORMATION) }
  }

  /**
   * The slotted-defaults baseline: the post-`endDefaults()` slice of the deep-copied execute
   * branch, trace markers stripped, i.e. the user body only (the slotted counterpart of
   * [extractPureUserBody]). Re-runs the locator on the copy: `deepCopyWithSymbols` preserves tree
   * structure, so it isolates the same region (null means the copy diverged; decline rather than
   * guess). No [isDefaultInit] filtering is needed, because every default init sits inside
   * `[0..endDefaultsIdx]`, which the slice excludes.
   */
  private fun extractPostDefaultsUserBody(
    bodyCopy: IrBlockBody,
    startIdx: Int,
    endIdx: Int,
    defaultParamSymbol: IrValueSymbol?,
  ): List<IrStatement>? {
    // Both shapes, in the order the injector tried them. This must admit whatever the injector
    // admitted: it re-runs the locator on the isomorphic copy to slice the baseline at the same
    // point, and missing the ungrouped shape would turn every such admission into a vaguer
    // `NO_ISOLABLE_USER_BODY`.
    val region = slottedDefaultsRegionOf(bodyCopy, startIdx, endIdx)
      ?: defaultParamSymbol?.let { ungroupedSlotWritingRegionOf(bodyCopy, startIdx, endIdx, it) }
      ?: return null
    return region.execBlock.statements.drop(region.endDefaultsIdx + 1)
      .filterNot { it is IrWhen && containsCallOwnLevel(it, IS_TRACE_IN_PROGRESS) }
  }

  /**
   * The declaration holding the group composer (what `startRestartGroup(key)` was assigned into):
   *  - (A) Kotlin/Native: a top-level `var $composer = <param>`, then reassigned; tried first;
   *  - (B) Kotlin/JVM: no local; the `[assignable]` `$composer` parameter is reassigned in place
   *    (as are defaulted parameters, so [shadowLocalFor] finds nothing there).
   * A restartable body matching neither is reported as
   * [AdapterSkipReasonCode.COMPOSER_HOLDER_UNRECOGNIZED].
   *
   * @param startIdx index of the `startRestartGroup` statement, or < 0 when there is none.
   */
  private fun composerHolderOf(
    statements: List<IrStatement>,
    startIdx: Int,
    fn: IrSimpleFunction,
  ): IrValueDeclaration? {
    // (A) Declared local: the Kotlin/Native shape.
    statements.filterIsInstance<IrVariable>()
      .firstOrNull { it.name.asString() == COMPOSER_LOCAL_NAME }
      ?.let { return it }
    // (B) Reassigned parameter: the target of the `startRestartGroup` store, accepted only if it is
    //     one of `fn`'s own assignable `Composer` parameters. Matched by the store's target rather
    //     than the first `Composer`-typed parameter, which a user-declared `Composer` parameter
    //     could shadow.
    if (startIdx < 0) return null
    val target = startRestartGroupAssignTarget(statements[startIdx]) ?: return null
    return fn.parameters.firstOrNull {
      it.symbol == target && it.isAssignable && it.type.classFqName == COMPOSER_FQN
    }
  }

  /**
   * The value symbol that `X = <...startRestartGroup(K)...>` assigns into within [stmt], i.e. the
   * holder in shape (B) of [composerHolderOf]. Searched own-level (never into a nested lambda,
   * which has its own composer) and only through the assignment's own value subtree, so an
   * unrelated `IrSetValue` beside the call cannot be mistaken for it.
   */
  private fun startRestartGroupAssignTarget(stmt: IrStatement): IrValueSymbol? {
    var found: IrValueSymbol? = null
    stmt.acceptVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found != null) return
        if (element is IrFunction) return // A nested lambda: a different function's composer.
        if (element is IrSetValue && containsCallOwnLevel(element.value, START_RESTART_GROUP)) {
          found = element.symbol
          return
        }
        element.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * The number of leading statements of a value composable's body that are its `$default` machinery
   * (shadow locals `var p$1 = p` and guarded inits `if ($default and N != 0) p$1 = <default>`), or
   * null when that run does not contain every default init (a user statement between them would run
   * twice).
   */
  private fun valueDefaultPrefixLength(body: IrBlockBody, defaultParamSymbol: IrValueSymbol): Int? {
    val paramSymbols = HashSet<IrValueSymbol>()
    fun isShadowDecl(st: IrStatement): Boolean = st is IrVariable && when (val init = st.initializer) {
      is IrGetValue -> paramSymbols.add(init.symbol).let { true }
      is IrTypeOperatorCall -> (init.argument as? IrGetValue)?.let {
        paramSymbols.add(it.symbol)
        true
      } ?: false
      else -> false
    }
    val stmts = body.statements
    val n = stmts.takeWhile { isShadowDecl(it) || isDefaultInit(it, defaultParamSymbol) }.size
    if (n == 0) return null
    if (stmts.take(n).none { isDefaultInit(it, defaultParamSymbol) }) return null
    if (stmts.drop(n).any { isDefaultInit(it, defaultParamSymbol) }) return null
    // No composer-traffic check here: nothing is moved, the prologue is only inserted after the
    // prefix, so a `= remember { ... }` default keeps its slot order
    // (`RealComposeValueDefaultPrologueTest`).
    return n
  }

  /**
   * Compose's shadow local for a defaulted parameter, `var <p>: <T>? = <p>`, which the `$default`
   * init reassigns while the parameter keeps the ABI placeholder. Found in [prefix] by its
   * initializer (a read of [paramSymbol], possibly cast), which works for both the original and the
   * deep copy. Null for a non-defaulted parameter.
   */
  private fun shadowLocalFor(prefix: List<IrStatement>, paramSymbol: IrValueSymbol): IrVariable? =
    prefix.filterIsInstance<IrVariable>().firstOrNull { v ->
      when (val init = v.initializer) {
        is IrGetValue -> init.symbol == paramSymbol
        is IrTypeOperatorCall -> (init.argument as? IrGetValue)?.symbol == paramSymbol
        else -> false
      }
    }

  /**
   * True iff [stmt] is a default-init `WHEN`, `if ($default and <bit> != 0) p = <default>`: origin
   * `IF` with a condition reading [defaultParamSymbol]. Only the condition is checked, because an
   * early-return guard's exit cleanup also reads `$default` in its body.
   */
  private fun isDefaultInit(stmt: IrStatement, defaultParamSymbol: IrValueSymbol): Boolean =
    stmt is IrWhen && stmt.origin == IrStatementOrigin.IF &&
      stmt.branches.any { readsValue(it.condition, defaultParamSymbol) }

  /** True iff [element]'s subtree reads [symbol] (the value analogue of [containsCall]). */
  private fun readsValue(element: IrElement, symbol: IrValueSymbol): Boolean {
    var found = false
    element.acceptVoid(object : IrVisitorVoid() {
      override fun visitElement(e: IrElement) {
        if (found) return
        if (e is IrGetValue && e.symbol == symbol) found = true
        if (!found) e.acceptChildrenVoid(this)
      }
    })
    return found
  }

  private fun intConst(v: Int): IrExpression =
    IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.intType, v)

  /**
   * The value of [e] when it is an `Int` built only from constants and `Int` operators, else null.
   * Compose writes a child's `$changed` as such an expression (`0b0110 or ($dirty and 0b1110)`),
   * and the remapper has already turned its `$dirty` read into `0` by the time the unstatic rewrite
   * sees it.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun constIntOf(e: IrExpression): Int? {
    if (e is IrConst) return e.value as? Int
    if (e !is IrCall) return null
    val fn = e.symbol.owner
    if (fn.parentClassOrNull?.symbol != pluginContext.irBuiltIns.intClass) return null
    var receiver: Int? = null
    var other: Int? = null
    for ((i, p) in fn.parameters.withIndex()) {
      val v = constIntOf(e.arguments[i] ?: return null) ?: return null
      if (p.kind == IrParameterKind.DispatchReceiver) receiver = v else if (other == null) other = v else return null
    }
    val a = receiver ?: return null
    return when (fn.name.asString()) {
      "inv" -> if (other == null) a.inv() else null
      "or" -> other?.let { a or it }
      "and" -> other?.let { a and it }
      "xor" -> other?.let { a xor it }
      "shl" -> other?.let { a shl it }
      "shr" -> other?.let { a shr it }
      "ushr" -> other?.let { a ushr it }
      "plus" -> other?.let { a + it }
      "minus" -> other?.let { a - it }
      "times" -> other?.let { a * it }
      else -> null
    }
  }

  private fun boolConst(v: Boolean): IrExpression =
    IrConstImpl.boolean(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.booleanType, v)

  /**
   * Compose's own `changed(p_i)` / `changedInstance(p_i)` calls from the `$dirty` prologue of
   * [bodyCopy] (which the splice deletes), keyed by parameter index. Reused rather than synthesised
   * because only Compose knows whether a parameter is stable (`changed`) or unstable
   * (`changedInstance`).
   */
  private fun paramChangedCallsIn(
    bodyCopy: IrBlockBody,
    startIdx: Int,
    endIdx: Int,
    sourceParams: List<IrValueParameter>,
    dirtyLocals: List<IrVariable>,
    shadows: Map<IrValueSymbol, IrVariable>,
  ): Map<Int, IrCall> {
    if (dirtyLocals.isEmpty()) return emptyMap()
    val dirtySymbols = dirtyLocals.mapTo(HashSet<IrValueSymbol>()) { it.symbol }
    val statements = bodyCopy.statements
    // A defaulted parameter is probed through Compose's `var <p> = <p>` shadow, not the parameter,
    // so the shadow must resolve to the same index or the probe is missed (common, e.g. an icon's
    // `tint`).
    val indexOfParam = buildMap {
      sourceParams.forEachIndexed { i, p ->
        put(p.symbol, i)
        shadows[p.symbol]?.let { put(it.symbol, i) }
      }
    }
    val out = LinkedHashMap<Int, IrCall>()
    // A prologue statement is one that declares or writes `$dirty` / `$dirty1`. Anchoring on that
    // rather than on "everything before the skip `WHEN`" is required: some bodies have a `$dirty`
    // prologue but no `skipToGroupEnd` (their skip envelope is a `Composer.shouldExecute`
    // conditional), so a window ending at the skip `WHEN` would find nothing. Nothing else at this
    // level writes the mask, so the window cannot widen into the user body.
    for (i in startIdx + 1 until endIdx) {
      val statement = statements[i]
      val isPrologue = (statement is IrVariable && statement.symbol in dirtySymbols) ||
        assignsAnyOf(statement, dirtySymbols)
      if (!isPrologue) continue
      statement.acceptVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        override fun visitCall(expression: IrCall) {
          val name = expression.symbol.owner.name.asString()
          if (name == COMPOSER_CHANGED || name == COMPOSER_CHANGED_INSTANCE) {
            // Search the whole call subtree for the parameter, not just its direct arguments:
            // `arguments[0]` is the dispatch receiver (`$composer`, itself an `IrGetValue`), and an
            // inline value-class parameter is probed unboxed (`changed(thickness.value)`), so the
            // read sits under an accessor call (`Dp`, `Color`). Only source parameters are in
            // `indexOfParam`, so the wider search cannot match anything else.
            var index: Int? = null
            expression.acceptVoid(object : IrVisitorVoid() {
              override fun visitElement(e: IrElement) {
                if (index == null) e.acceptChildrenVoid(this)
              }

              override fun visitGetValue(get: IrGetValue) {
                if (index == null) index = indexOfParam[get.symbol]
              }
            })
            index?.let { out.putIfAbsent(it, expression) }
          }
          expression.acceptChildrenVoid(this)
        }
      })
    }
    return out
  }

  /** True iff [element]'s subtree writes any of [symbols] (finds `$dirty` prologue statements). */
  private fun assignsAnyOf(element: IrElement, symbols: Set<IrValueSymbol>): Boolean {
    var found = false
    element.acceptVoid(object : IrVisitorVoid() {
      override fun visitElement(e: IrElement) {
        if (!found) e.acceptChildrenVoid(this)
      }

      override fun visitSetValue(expression: IrSetValue) {
        if (expression.symbol in symbols) found = true
        if (!found) expression.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * The parameter slot a Compose `ParamState` field mask selects, or null when [fieldMask] is not
   * one.
   *
   * Compose packs one 3-bit `ParamState` per parameter starting at bit 1 (bit 0 is the force flag),
   * so slot `i`'s mask is exactly `0b111 shl (3i + 1)`. Anything else (a multi-field mask, a
   * misaligned mask, the low-bit mask) is not a single parameter's field and is refused.
   */
  private fun paramStateSlotOf(fieldMask: Int): Int? {
    if (fieldMask <= 0) return null
    val lowest = fieldMask.countTrailingZeroBits()
    if (lowest < 1 || (lowest - 1) % COMPOSE_BITS_PER_SLOT != 0) return null
    if (fieldMask != PARAM_STATE_MASK shl lowest) return null
    val slot = (lowest - 1) / COMPOSE_BITS_PER_SLOT
    if (slot >= COMPOSE_SLOTS_PER_INT) return null
    return slot
  }

  /**
   * The index of `androidx.compose.runtime.cache`'s `invalid` argument in [call], or `-1`. Every
   * lowered `remember` and lambda memoisation becomes this call, and `invalid` is the one place a
   * mask read is an invalidation predicate. Matched by shape (name, a `Composer` parameter, a
   * parameter named `invalid`); IR inlining of `cache` happens later in the backend.
   */
  private fun composerCacheInvalidArgIndex(call: IrCall): Int {
    val callee = call.symbol.owner
    if (callee.name.asString() != COMPOSER_CACHE) return -1
    if (callee.parameters.none { it.type.classFqName == COMPOSER_FQN }) return -1
    return callee.parameters.indexOfFirst { it.name.asString() == PARAM_INVALID }
  }

  /** True iff [element]'s subtree contains an [IrCall] whose callee simple name is [name]. */
  private fun containsCall(element: IrElement, name: String): Boolean {
    var found = false
    element.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(e: IrElement) {
        if (!found) e.acceptChildrenVoid(this)
      }

      override fun visitCall(expression: IrCall) {
        if (expression.symbol.owner.name.asString() == name) found = true
        if (!found) expression.acceptChildrenVoid(this)
      }
    })
    // Also inspect the element itself (acceptChildrenVoid starts at children).
    if (!found && element is IrCall && element.symbol.owner.name.asString() == name) found = true
    return found
  }

  /**
   * [containsCall], but stopping at nested function boundaries: a lambda inside [element] is
   * another function. Used for "does this body itself do X", since a capturing `@Composable` lambda
   * argument (lowered to an inline `composableLambda(...) { c, changed -> ... }`) carries its own
   * skip envelope and trace markers inside this body's subtree. Not used for [BLOCK_FOR], where a
   * `blockFor` anywhere means a hand-written adapter.
   */
  private fun containsCallOwnLevel(element: IrElement, name: String): Boolean {
    var found = false
    element.acceptVoid(object : IrVisitorVoid() {
      override fun visitElement(e: IrElement) {
        if (found) return
        if (e is IrFunction) return // A nested lambda or local fun: a different function's statements.
        if (e is IrCall && e.symbol.owner.name.asString() == name) {
          found = true
          return
        }
        e.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * True iff [element] makes, at its own level, a call that takes or is made on a `Composer`
   * (`$composer.cache(...)`, `remember(calc, $composer, 0)`, `sourceInformationMarkerStart(...)`),
   * i.e. participates in the composition and so cannot be moved without shifting slots. Checking
   * that a `Composer` crosses the call is stable across Compose versions where call names are not.
   * Own-level, because a nested lambda's composer traffic belongs to its own group. Runs before
   * HotSwan's other passes, so only Compose's own traffic is seen.
   */
  private fun touchesComposerOwnLevel(element: IrElement): Boolean {
    var found = false
    element.acceptVoid(object : IrVisitorVoid() {
      override fun visitElement(e: IrElement) {
        if (found) return
        if (e is IrFunction) return // A nested lambda or local fun: a different function's composer.
        if (e is IrCall && e.arguments.any { it?.type?.classFqName == COMPOSER_FQN }) {
          found = true
          return
        }
        e.acceptChildrenVoid(this)
      }
    })
    return found
  }

  /**
   * True iff [body] calls `HotSwanBlocks.blockFor`, i.e. is already a HotSwan adapter (hand-written
   * or generated); blanket mode leaves it alone rather than give it a second registry key.
   * Compose's own `composableLambda` / `rememberComposableLambda` do not count: Compose emits them
   * for every non-inline `@Composable` lambda argument, and those are copied into the baseline like
   * any other code.
   */
  private fun bodyReferencesAdapterRuntime(body: IrBlockBody): Boolean =
    containsCall(body, BLOCK_FOR)

  /**
   * The `object` singleton that may replace [dispatchReceiver] inside an extracted baseline, or
   * null for a live instance.
   *
   * A body reads its receiver through `IrGetValue(<dispatch param>)`, which survives the deep copy
   * and makes the baseline lambda capturing; `composableLambda(tracked = true)` would then see a
   * new block on every recomposition and loop. For an `object` member, `this` is rewritten to
   * `IrGetObjectValue` ([BaselineRemapper.dstDispatchObject]), so the lambda stays a singleton. A
   * live instance gets null and is declined by guard (3) only if the body reads `this`. `expect`,
   * local and anonymous objects are not substitutable.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun dispatchObjectOf(dispatchReceiver: IrValueParameter): IrClass? =
    addressableReceiverClassOf(dispatchReceiver)?.takeIf { it.kind == ClassKind.OBJECT && !it.isExpect }

  /**
   * [dispatchReceiver]'s class when it is named and not local, else null. A member of an anonymous
   * object has `<no name provided>` in its FQN, so two such members in one file would share a
   * funKey; local classes are not unique within the file either, and could not be reached from a
   * delta entry.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun addressableReceiverClassOf(dispatchReceiver: IrValueParameter): IrClass? {
    val cls = dispatchReceiver.type.classOrNull?.owner ?: return null
    if (cls.name.isSpecial || cls.fqNameWhenAvailable == null) return null
    var parent: IrDeclarationParent? = runCatching { cls.parent }.getOrNull()
    var hops = 0
    while (parent != null) {
      if (parent is IrFunction) return null // Declared inside a function: the name is not unique in the file.
      if (hops++ >= MAX_RECEIVER_PARENT_HOPS) return null
      parent = (parent as? IrDeclaration)?.let { runCatching { it.parent }.getOrNull() }
    }
    return cls
  }

  /**
   * True iff [receiver] (an extension or context parameter) renders an identifying funKey token. An
   * anonymous or local class type, or a type parameter `bareTpTokenOrFq` cannot index (rendered
   * `"?"`), would make the token ambiguous; an indexable type parameter (`fun <T> T.Foo()` renders
   * `?0`) is fine.
   */
  private fun receiverKeyTokenIsAddressable(receiver: IrValueParameter): Boolean =
    if (receiver.type.classOrNull != null) {
      addressableReceiverClassOf(receiver) != null
    } else {
      bareTpTokenOrFq(receiver) != UNINDEXABLE_TYPE_PARAM_TOKEN
    }

  /**
   * The first `super` call in [statements], or null. A super call is only legal inside its own
   * class, so it cannot move into the baseline lambda; such composables are left native.
   */
  private fun superCallIn(statements: List<IrStatement>): IrCall? {
    var found: IrCall? = null
    val visitor = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (found != null) return
        if (element is IrCall && element.superQualifierSymbol != null) {
          found = element
          return
        }
        element.acceptChildrenVoid(this)
      }
    }
    statements.forEach { if (found == null) it.acceptVoid(visitor) }
    return found
  }

  /**
   * True iff any of [statements] reads or writes a value (`IrGetValue` / `IrSetValue`) that is
   * neither one of [boundParams] (the baseline lambda's own `a_i` / `c` / `changed`) nor declared
   * within [statements] (a local, or a nested lambda's parameter). Delegates to
   * [firstForeignValue].
   */
  private fun referencesForeignValues(
    statements: List<IrStatement>,
    boundParams: Set<IrValueSymbol>,
  ): Boolean = firstForeignValue(statements, boundParams) != null

  /**
   * The first value [statements] reads or writes that is neither in [boundParams] (the lambda's own
   * parameters) nor declared within [statements], or null. Such a reference would dangle once the
   * baseline is lifted out. Returns the symbol so the caller can report which capture refused (an
   * instance receiver and `$dirty` get different reason codes).
   */
  private fun firstForeignValue(
    statements: List<IrStatement>,
    boundParams: Set<IrValueSymbol>,
  ): IrValueSymbol? {
    val declared = HashSet<IrValueSymbol>(boundParams)
    val collector = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        when (element) {
          is IrVariable -> declared.add(element.symbol)
          is IrValueParameter -> declared.add(element.symbol)
        }
        element.acceptChildrenVoid(this)
      }
    }
    statements.forEach { it.acceptVoid(collector) }
    var foreign: IrValueSymbol? = null
    val checker = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (foreign != null) return
        when (element) {
          is IrGetValue -> if (element.symbol !in declared) foreign = element.symbol
          is IrSetValue -> if (element.symbol !in declared) foreign = element.symbol
        }
        if (foreign == null) element.acceptChildrenVoid(this)
      }
    }
    statements.forEach { if (foreign == null) it.acceptVoid(checker) }
    return foreign
  }

  /**
   * The memo re-init arm's salt for a body, or null when the arm is off: a hash of the pre-remap
   * statements (so the arm does not hash itself, and app and delta builds agree). Forced odd so it
   * never equals the interpreted body's even `MEMO_ARM_INTERPRETED`; a failing `dump()` gives 1,
   * because the producer pays the arm slot at every lambda cache site.
   */
  private fun memoSaltFor(statements: List<IrStatement>): Int? {
    if (!memoReinitArm) return null
    if (composerChangedIntFn == null || booleanOrFn == null) return null
    return runCatching { statements.joinToString("\n") { it.dump() }.hashCode() }.getOrDefault(1) or 1
  }

  private fun info(msg: String) = System.out.println("[HotSwan v2] $msg")
  private fun warn(msg: String) = System.out.println("[HotSwan v2] $msg")

  /**
   * Post-copy fix-up for the baseline lambda, mapping references to declarations outside the
   * extracted subtree onto the lambda's own parameters: the composer holder to `c`, each block
   * parameter (and a defaulted parameter's shadow local) to `a_i as <T_i>`, `IrReturn(srcFn)` to
   * `IrReturn(lambdaFn)`, and the `$changed` / `$dirty` masks as described below. Like
   * [SiblingBodyRetargeter], plus the casts the erased signature needs.
   *
   * A mask read means opposite things in its two possible places:
   *  1. Forwarded to a child (`Child(p, $composer, $dirty and 0b1110)`): `0` means "assume
   *     changed", which is conservative and matches what the op-stream interpreter passes. It stays
   *     `0`.
   *  2. In the `invalid` argument of `Composer.cache` (`($dirty and 0b1110) == 0b0100`): `0` would
   *     make the predicate a constant `false` and freeze the memo with the values it first
   *     captured. There it becomes the baseline's own `changed` parameter, which the shell fills
   *     with the real `$dirty`.
   */
  private inner class BaselineRemapper(
    /**
     * The group-composer holder as the copied body references it: a copied `IrVariable`
     * (declared-local shape) or `fn`'s own assignable `$composer` parameter (reassigned-parameter
     * shape; the copy keeps the external reference). Every read and write of it becomes the
     * baseline's `c`.
     */
    private val srcComposerHolder: IrValueDeclaration,
    srcValueParams: List<IrValueParameter>,
    private val srcChanged: IrValueParameter?,
    /** Arity above 9: the second `$changed1` mask, remapped to the baseline's `changed1`. */
    private val srcChanged1: IrValueParameter?,
    /**
     * Compose's `$dirty` skip-mask local, or null for a non-skippable body. Its declaration stays
     * in `fn`, so reads are rewritten as described in the class KDoc (`0` for a child, [dstChanged]
     * in a [COMPOSER_CACHE] predicate). Every other outer capture still trips
     * `referencesForeignValues`.
     */
    private val srcDirty: IrVariable?,
    /** Arity above 10, skippable: the second `$dirty1` local, rewritten like [srcDirty]. */
    private val srcDirty1: IrVariable?,
    /**
     * Defaulted source parameter to its copied shadow local (`var <p> = <p>`), keyed on the
     * original parameter symbol. A defaulted parameter is read through this shadow, so the shadow
     * must remap to the same `a_i`. Empty for a body without defaulted parameters.
     */
    srcShadows: Map<IrValueSymbol, IrVariable>,
    /**
     * The composable's dispatch receiver (`this`), or null for a top-level composable. A read of it
     * is rewritten to the singleton read only when [dstDispatchObject] is non-null; otherwise it is
     * left so guard (3) sees it and declines (see [dispatchObjectOf]).
     */
    private val srcDispatchReceiver: IrValueParameter? = null,
    /**
     * The `object` that [srcDispatchReceiver] denotes, when it is one. `IrGetValue(this)` becomes
     * `IrGetObjectValue(<this object>)`, the same value but not a capture, so the baseline lambda
     * stays a non-capturing singleton and `composableLambda(tracked = true)` never swaps `_block`.
     * Null: no rewrite.
     */
    private val dstDispatchObject: IrClass? = null,
    /**
     * Source-parameter index to Compose's own `$composer.changed(p_i)` / `changedInstance(p_i)`
     * call, taken from the `$dirty` prologue the splice drops. See [honestChangedFor].
     */
    private val srcParamChangedCalls: Map<Int, IrCall>,
    private val dstComposer: IrValueParameter,
    dstValueParams: List<IrValueParameter>,
    private val dstChanged: IrValueParameter,
    /** Arity above 9: the baseline's own trailing `changed1` parameter (else null). */
    private val dstChanged1: IrValueParameter?,
    private val srcFn: IrSimpleFunction,
    private val dstFn: IrSimpleFunction,
    /**
     * The body's salt for the one-shot memo re-init arm, or null when [memoReinitArm] is off (every
     * build except the iOS simulator dynamic-cache one) or the symbols the arm needs are absent.
     * Computed from the pre-remap body, so the arm cannot feed back into its own input.
     */
    private val memoSalt: Int? = null,
    /** The copied body's `State`-delegated locals by accessor, for [everyCaptureKeyed]. */
    private val delegates: Map<IrSimpleFunction, IrVariable> = emptyMap(),
  ) : IrElementTransformerVoid() {

    /**
     * Source value symbol to (its erased lambda parameter `a_i`, the parameter's type for the
     * cast). Holds an entry for each block parameter and, for a defaulted one, its shadow local,
     * both pointing at the same `a_i`, so whichever the body reads resolves to `a_i`.
     */
    private val valueParamMap: Map<IrValueSymbol, Pair<IrValueParameter, IrType>> =
      buildMap {
        srcValueParams.indices.forEach { i ->
          val entry = dstValueParams[i] to srcValueParams[i].type
          put(srcValueParams[i].symbol, entry)
          srcShadows[srcValueParams[i].symbol]?.let { put(it.symbol, entry) }
        }
      }

    /**
     * True only while transforming the `invalid` argument of a [COMPOSER_CACHE] call, the one
     * context where a mask read is an invalidation predicate rather than a child's `$changed`.
     * Scoped by [visitCall]; see the class KDoc.
     */
    private var maskHonest: Boolean = false

    /**
     * Rewrites `((<mask> and M) == differentBits(i))` inside a `cache` predicate to Compose's own
     * `$composer.changed(p_i)` from the dropped `$dirty` prologue, or returns null (the mask read
     * then becomes `0`). The resulting shape is one Compose emits for lambdas capturing locals, and
     * keeps the change tracking inside the funKey group instead of the outer restart group.
     */
    private fun honestChangedFor(call: IrCall): IrExpression? {
      if (call.symbol.owner.name.asString() != EQEQ_NAME) return null
      val lhs = call.arguments.getOrNull(0) as? IrCall ?: return null
      val wanted = (call.arguments.getOrNull(1) as? IrConst)?.value as? Int ?: return null
      if (lhs.symbol.owner.name.asString() != INT_AND_NAME) return null
      val maskRead = lhs.arguments.getOrNull(0) as? IrGetValue ?: return null
      val fieldMask = (lhs.arguments.getOrNull(1) as? IrConst)?.value as? Int ?: return null

      val word = when (maskRead.symbol) {
        srcDirty?.symbol, srcChanged?.symbol -> 0
        srcDirty1?.symbol, srcChanged1?.symbol -> 1
        else -> return null
      }
      val slotInWord = paramStateSlotOf(fieldMask) ?: return null
      // `ParamState.Different` (`0b010`) in that slot's field: the only comparison this rewrites.
      if (wanted != PARAM_STATE_DIFFERENT shl (COMPOSE_BITS_PER_SLOT * slotInWord + 1)) return null

      val paramIndex = word * COMPOSE_SLOTS_PER_INT + slotInWord
      val changedCall = srcParamChangedCalls[paramIndex] ?: return null
      // A fresh copy per use: two memo sites may test the same parameter, and an IR node has one
      // parent.
      return changedCall.deepCopyWithSymbols(dstFn)
    }

    /**
     * Two jobs, both about `Composer.cache(invalid, block)`:
     *  1. scope [maskHonest] over its `invalid` argument and nothing else; the `block` argument
     *     (the memoised body) is transformed with the ordinary rules, so a nested child call still
     *     gets `0`;
     *  2. inside that scope, replace a whole `((<mask> and M) == differentBits(i))` term with
     *     Compose's own `$composer.changed(p_i)` call ([honestChangedFor]).
     */
    override fun visitCall(expression: IrCall): IrExpression {
      val invalidIdx = composerCacheInvalidArgIndex(expression)
      if (invalidIdx >= 0) {
        for (i in expression.arguments.indices) {
          val arg = expression.arguments[i] ?: continue
          val outer = maskHonest
          maskHonest = i == invalidIdx
          expression.arguments[i] = arg.transform(this, null)
          maskHonest = outer
        }
        memoCacheSites++
        everyCaptureKeyed(expression, invalidIdx)?.let { (keys, added) ->
          expression.arguments[invalidIdx] = keys
          memoKeyedSites++
          memoKeysAdded += added
        }
        memoReinitArmFor(expression)?.let { arm ->
          memoArmedSites++
          // `arm.or(<honest predicate>)`, in that order: the dispatch receiver is evaluated first,
          // so the arm's `Composer.changed` slot comes before the predicate's, at the same position
          // in the compiled baseline and in every delta built from the same source, which keeps the
          // slot runs comparable.
          expression.arguments[invalidIdx] = orCall(arm, expression.arguments[invalidIdx]!!)
        }
        return expression
      }
      if (maskHonest) {
        honestChangedFor(expression)?.let { return it.transform(this, null) }
      }
      return super.visitCall(expression).also { if (it is IrCall) unstaticChangedArgs(it) }
    }

    /** The function a temporary built here belongs to: the innermost one being transformed, else [dstFn]. */
    private val functionStack = ArrayDeque<IrDeclarationParent>()

    override fun visitFunction(declaration: IrFunction): IrStatement {
      functionStack.addLast(declaration)
      try {
        return super.visitFunction(declaration)
      } finally {
        functionStack.removeLast()
      }
    }

    /**
     * No child call in this body may claim `ParamState.Static`: a library callee trusts "Static"
     * and never compares or re-runs that argument, so an edit to it would be invisible in a swapped
     * body (`RealComposeStaticLibraryArgumentTest`). Each Static slot becomes what the interpreted
     * call bakes (`ComposableThunkInjector.buildComposableCall`): Uncertain for a value,
     * `Different` for a `@Composable` lambda, so compiled and interpreted calls give the callee the
     * same slots.
     */
    private fun unstaticChangedArgs(call: IrCall) {
      if (!unstaticChangedEnabled()) return
      lambdaInvokeMask(call)?.let { (maskIndex, lambdaBits) ->
        call.arguments[maskIndex]?.let { call.arguments[maskIndex] = unstaticMaskExpr(it, lambdaBits) }
        return
      }
      val callee = call.symbol.owner
      val slots = changedSlotsOf(callee)
      for ((i, p) in callee.parameters.withIndex()) {
        if (p.kind != IrParameterKind.Regular) continue
        val word = changedMaskWordOf(p.name.asString()) ?: continue
        val mask = call.arguments[i] ?: continue
        call.arguments[i] = unstaticMaskExpr(mask, lambdaLowBits(slots, word))
      }
    }

    /**
     * For `invoke` on a `@Composable` lambda: the index of its mask argument (the last one, after
     * the Composer) and the low state bits of its lambda-typed slots, or null for any other call.
     * The lambda keeps its skip check, so a Static claim would hide edits as for any call
     * (`RealComposeStaticLambdaArgumentTest`). More than one mask word is left as is.
     */
    private fun lambdaInvokeMask(call: IrCall): Pair<Int, Int>? {
      val callee = call.symbol.owner
      if (callee.name.asString() != "invoke") return null
      val receiver = callee.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
      if (receiver < 0 || call.arguments[receiver]?.type?.isLoweredComposableLambda() != true) return null
      val regular = callee.parameters.indices.filter { callee.parameters[it].kind == IrParameterKind.Regular }
      // Value slots, then the Composer, then the one mask word.
      if (regular.size < 2 || regular.size - 2 > COMPOSE_SLOTS_PER_INT) return null
      var lambdaBits = 0
      for ((slot, index) in regular.dropLast(2).withIndex()) {
        if (call.arguments[index]?.type?.isLoweredComposableLambda() == true) {
          lambdaBits = lambdaBits or (1 shl (COMPOSE_BITS_PER_SLOT * slot + 1))
        }
      }
      return regular.last() to lambdaBits
    }

    private fun unstaticMaskExpr(mask: IrExpression, lambdaLowBits: Int): IrExpression {
      constIntOf(mask)?.let { return intConst(unstaticChangedMask(it, lambdaLowBits)) }
      val ops = intBitOps ?: return mask
      val tmp = IrVariableImpl(
        SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
        IrVariableSymbolImpl(), Name.identifier("hotswanChanged"), pluginContext.irBuiltIns.intType,
        isVar = false, isConst = false, isLateinit = false,
      ).apply {
        initializer = mask
        parent = functionStack.lastOrNull() ?: dstFn
      }
      fun read(): IrExpression = IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, tmp.type, tmp.symbol)
      fun call(op: String, receiver: IrExpression, arg: IrExpression?): IrExpression {
        val fn = ops.getValue(op)
        return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, fn).apply {
          for ((j, q) in fn.owner.parameters.withIndex()) {
            arguments[j] = if (q.kind == IrParameterKind.DispatchReceiver) receiver else arg
          }
        }
      }

      // mask and (((statics and VALUE) * 3) or (statics and LAMBDA)).inv(): see [unstaticChangedMask].
      fun statics(): IrExpression = call("and", read(), call("ushr", read(), intConst(1)))
      val valueLowBits = PARAM_STATE_LOW_BITS and lambdaLowBits.inv()
      var clear = call("times", call("and", statics(), intConst(valueLowBits)), intConst(3))
      if (lambdaLowBits != 0) clear = call("or", clear, call("and", statics(), intConst(lambdaLowBits)))
      val cleared = call("and", read(), call("inv", clear, null))
      return IrBlockImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.intType, null, listOf(tmp, cleared))
    }

    /**
     * Keys a Compose-memoized lambda by every capture, in first-use order. Compose skips comparing
     * captures it proves static, but the op-stream producer (which runs before Compose's stability
     * inference) pays one `changed` slot per capture; the mismatch would make the interpreted run a
     * slot longer and misread the compiled slots. Adding the elided comparisons costs Compose one
     * slot each and changes nothing else. Returns the new key expression and how many keys were
     * added, or null to leave the site as Compose wrote it.
     */
    private fun everyCaptureKeyed(cache: IrCall, invalidIdx: Int): Pair<IrExpression, Int>? {
      if (!memoEveryCapture || memoSalt == null || booleanOrFn == null) return null
      if (!cachesALambda(cache)) return null
      // Compose's memoization only: Compose builds the calculation itself at synthetic offsets,
      // while a user's `remember { lambda }` has source braces around the lambda. A user's keys are
      // the user's; adding one would re-run their calculation on a change they did not key it on.
      val calculation = cache.arguments.firstOrNull { it is IrFunctionExpression } as? IrFunctionExpression ?: return null
      if (calculation.function.startOffset >= 0) return null
      // From here the site is Compose's memo of a lambda: a refusal leaves it off the producer's
      // model and is counted.
      var at: IrElement = cache
      fun declined(reason: String): Pair<IrExpression, Int>? {
        memoKeyDeclines++
        memoKeyDeclineSites += MemoKeyDecline(
          srcFn.fileOrNull?.fileEntry?.name, at.startOffset, at.endOffset, srcFn.fqNameWhenAvailable?.asString() ?: srcFn.name.asString(), reason,
        )
        return null
      }
      val lambda = cachedLambda(cache) ?: return declined("no lambda in the cache block")
      at = lambda
      val captures = LambdaCaptures.of(lambda.function, delegates) ?: return declined("capture analysis refused")
      if (captures.isEmpty()) return null
      val leaves = ArrayList<IrExpression>()
      orLeaves(cache.arguments[invalidIdx] ?: return declined("no invalid argument"), leaves)
      val keyed = HashMap<IrValueSymbol, IrExpression>()
      for (leaf in leaves) {
        if (leaf is IrConst && leaf.value == false) continue // Compose's key list when every capture was static.
        val subject = changedSubject(leaf) ?: return declined("a key that is not changed(capture): ${leaf.render().take(80)}")
        if (captures.none { it.symbol == subject }) return declined("a key on a non-capture")
        if (keyed.put(subject, leaf) != null) return declined("a capture keyed twice")
      }
      val inOrder = captures.mapNotNull { keyed[it.symbol] }
      if (keyed.size == captures.size && inOrder == leaves.filterNot { it is IrConst }) return null
      val composer = cache.arguments.withIndex().firstOrNull { (i, _) ->
        cache.symbol.owner.parameters.getOrNull(i)?.type?.classFqName == COMPOSER_FQN
      }?.value ?: return declined("no composer argument")
      var added = 0
      val keys = captures.map { c ->
        keyed[c.symbol] ?: (changedKeyOf(composer, c) ?: return declined("no changed overload for ${c.type.render()}")).also { added++ }
      }
      return keys.reduce { acc, k -> orCall(acc, k) } to added
    }

    /** The lambda [cache]'s block returns (see [cachesALambda]). */
    private fun cachedLambda(cache: IrCall): IrFunctionExpression? {
      val block = cache.arguments.firstOrNull { it is IrFunctionExpression } as? IrFunctionExpression ?: return null
      val body = block.function.body as? IrBlockBody ?: return null
      val returned = body.statements.filterIsInstance<IrReturn>().lastOrNull()?.value
        ?: body.statements.lastOrNull() as? IrExpression
        ?: return null
      return unwrapCasts(returned) as? IrFunctionExpression
    }

    /** The operands of a chain of `Boolean.or` calls, in evaluation order. */
    private fun orLeaves(e: IrExpression, out: MutableList<IrExpression>) {
      val or = booleanOrFn
      if (e is IrCall && e.symbol == or) {
        val receiver = e.arguments[e.symbol.owner.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }]
        val other = e.arguments[e.symbol.owner.parameters.indexOfFirst { it.kind == IrParameterKind.Regular }]
        if (receiver != null && other != null) {
          orLeaves(receiver, out)
          orLeaves(other, out)
          return
        }
      }
      out += e
    }

    /**
     * The value a `Composer.changed` / `changedInstance` key compares: the variable under its casts
     * and, for a value class Compose unboxed, under the getters of its underlying values. Null
     * otherwise.
     */
    private fun changedSubject(leaf: IrExpression): IrValueSymbol? {
      val call = leaf as? IrCall ?: return null
      val name = call.symbol.owner.name.asString()
      if (name != COMPOSER_CHANGED && name != COMPOSER_CHANGED_INSTANCE) return null
      if (call.symbol.owner.parentClassOrNull?.fqNameWhenAvailable != COMPOSER_FQN) return null
      val regular = call.symbol.owner.parameters.indexOfFirst { it.kind == IrParameterKind.Regular }
      var v: IrExpression? = call.arguments.getOrNull(regular)
      while (true) {
        v = when (val x = v?.let(::unwrapCasts)) {
          is IrGetValue -> return x.symbol
          is IrCall -> x.arguments.getOrNull(x.symbol.owner.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver })
            ?.takeIf { x.symbol.owner.correspondingPropertySymbol != null }
          else -> return null
        }
      }
    }

    /**
     * `composer.changed(<capture>)` with the overload Compose would pick: a non-null value class
     * unboxed through its underlying values to the innermost one (as the producer's
     * `memoCaptureSlot` pays it), a primitive's own overload, `Any?` for the rest. Null for a value
     * class whose innermost value is nullable or not a primitive, which the producer refuses to pay
     * as well.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun changedKeyOf(composer: IrExpression, capture: IrValueDeclaration): IrExpression? {
      var value: IrExpression = IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, capture.type, capture.symbol)
      var type = capture.type
      var unboxed = false
      while (!type.isNullable()) {
        val cls = type.classOrNull?.owner?.takeIf { it.isValue } ?: break
        val underlying = cls.primaryConstructor?.parameters?.singleOrNull { it.kind == IrParameterKind.Regular } ?: return null
        val getter = cls.declarations.filterIsInstance<IrProperty>()
          .singleOrNull { it.name == underlying.name }?.getter ?: return null
        value = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, getter.symbol).apply {
          arguments[0] = value
        }
        type = underlying.type
        unboxed = true
      }
      val overloadKey = when {
        type.isNullable() -> if (unboxed) return null else "?"
        type.classFqName?.asString() in PRIMITIVE_FQNS -> type.classFqName!!.asString()
        unboxed -> return null
        else -> "?"
      }
      val changed = composerChangedByType[overloadKey] ?: return null
      return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, changed).apply {
        for ((i, p) in changed.owner.parameters.withIndex()) {
          arguments[i] = if (p.kind == IrParameterKind.Regular) value else composer.deepCopyWithSymbols(dstFn)
        }
      }
    }

    /**
     * `$composer.changed(<memoSalt>)` for a [COMPOSER_CACHE] call that memoises a lambda, else
     * null: when the arm is off, when the cached value is not a lambda (state and values must not
     * re-run; an `object : ...` is not an `IrFunctionExpression`), or when the composer argument
     * cannot be read.
     */
    private fun memoReinitArmFor(call: IrCall): IrExpression? {
      val salt = memoSalt ?: return null
      val changedFn = composerChangedIntFn ?: return null
      if (!cachesALambda(call)) return null
      val composerArg = call.arguments.withIndex().firstOrNull { (i, _) ->
        call.symbol.owner.parameters.getOrNull(i)?.type?.classFqName == COMPOSER_FQN
      }?.value ?: return null
      return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, changedFn).apply {
        for ((i, p) in changedFn.owner.parameters.withIndex()) {
          arguments[i] = if (p.kind == IrParameterKind.Regular) {
            IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.intType, salt)
          } else {
            // A fresh read per emission: the composer expression already has a place in the tree.
            composerArg.deepCopyWithSymbols(dstFn)
          }
        }
      }
    }

    /**
     * Whether [call]'s `block` argument produces a lambda.
     *
     * `Composer.cache(invalid) { ... }`'s block is an `IrFunctionExpression` of type `() -> T`;
     * what matters is what its body returns. A memoised lambda returns an `IrFunctionExpression`
     * (possibly through an implicit cast); a `remember` of state or a computed value does not.
     */
    private fun cachesALambda(call: IrCall): Boolean {
      val block = call.arguments.firstOrNull { it is IrFunctionExpression } as? IrFunctionExpression
        ?: return false
      val body = block.function.body as? IrBlockBody ?: return false
      val returned = body.statements.filterIsInstance<IrReturn>().lastOrNull()?.value
        ?: body.statements.lastOrNull() as? IrExpression
        ?: return false
      return unwrapCasts(returned) is IrFunctionExpression
    }

    private fun unwrapCasts(e: IrExpression): IrExpression =
      if (e is IrTypeOperatorCall) unwrapCasts(e.argument) else e

    /** `a.or(b)` (see [booleanOrFn]); falls back to `a` alone, never `||`, if `or` is missing. */
    private fun orCall(a: IrExpression, b: IrExpression): IrExpression {
      val or = booleanOrFn ?: return a
      return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, or).apply {
        for ((i, p) in or.owner.parameters.withIndex()) {
          arguments[i] = if (p.kind == IrParameterKind.DispatchReceiver) a else b
        }
      }
    }

    override fun visitGetValue(expression: IrGetValue): IrExpression {
      if (expression.symbol == srcComposerHolder.symbol) {
        return IrGetValueImpl(
          expression.startOffset,
          expression.endOffset,
          dstComposer.type,
          dstComposer.symbol,
        )
      }
      if (srcChanged != null && expression.symbol == srcChanged.symbol) {
        return IrGetValueImpl(
          expression.startOffset,
          expression.endOffset,
          dstChanged.type,
          dstChanged.symbol,
        )
      }
      if (srcChanged1 != null && dstChanged1 != null && expression.symbol == srcChanged1.symbol) {
        return IrGetValueImpl(
          expression.startOffset,
          expression.endOffset,
          dstChanged1.type,
          dstChanged1.symbol,
        )
      }
      // `$dirty` / `$dirty1` forwarded to a child become `0` ("assume changed"): this removes the
      // dangling outer-local read, is slot-faithful, and matches what the op-stream interpreter
      // passes to children. A mask read inside a `Composer.cache` predicate never reaches here;
      // [visitCall] has already replaced the comparison it sits in.
      if (srcDirty != null && expression.symbol == srcDirty.symbol) {
        return IrConstImpl.int(
          expression.startOffset,
          expression.endOffset,
          pluginContext.irBuiltIns.intType,
          0,
        )
      }
      if (srcDirty1 != null && expression.symbol == srcDirty1.symbol) {
        return IrConstImpl.int(
          expression.startOffset,
          expression.endOffset,
          pluginContext.irBuiltIns.intType,
          0,
        )
      }
      // `this` on an `object` member becomes the singleton read: the same value but not a capture,
      // so the baseline lambda stays a singleton and `composableLambda(tracked = true)` never sees
      // `block != _block`. An instance receiver falls through untouched, so guard (3) declines it
      // with [AdapterSkipReasonCode.RECEIVER_CAPTURE].
      if (dstDispatchObject != null && expression.symbol == srcDispatchReceiver?.symbol) {
        return IrGetObjectValueImpl(
          expression.startOffset,
          expression.endOffset,
          expression.type,
          dstDispatchObject.symbol,
        )
      }
      val mapped = valueParamMap[expression.symbol]
      if (mapped != null) {
        val (dstParam, srcType) = mapped
        val aGet = IrGetValueImpl(
          expression.startOffset,
          expression.endOffset,
          dstParam.type,
          dstParam.symbol,
        )
        // Not a plain cast: for a `@Composable` lambda parameter the JVM's arity probe would reject
        // the `ComposableLambdaImpl` (see [castSkippingFunctionArityProbe]).
        return castSkippingFunctionArityProbe(
          aGet,
          srcType,
          pluginContext.irBuiltIns.anyType,
          pluginContext.platform.isJvm(),
          expression.startOffset,
          expression.endOffset,
        )
      }
      return super.visitGetValue(expression)
    }

    override fun visitSetValue(expression: IrSetValue): IrExpression {
      val t = super.visitSetValue(expression) as IrSetValue
      if (t.symbol == srcComposerHolder.symbol) {
        return IrSetValueImpl(
          t.startOffset,
          t.endOffset,
          t.type,
          dstComposer.symbol,
          t.value,
          t.origin,
        )
      }
      return t
    }

    override fun visitReturn(expression: IrReturn): IrExpression {
      val t = super.visitReturn(expression) as IrReturn
      if (t.returnTargetSymbol == srcFn.symbol) {
        return IrReturnImpl(t.startOffset, t.endOffset, t.type, dstFn.symbol, t.value)
      }
      return t
    }
  }

  internal companion object {
    private val RELOAD_PKG: FqName = FqName("com.skydoves.compose.hotswan.reload")
    private val COMPOSE_INTERNAL_PKG: FqName = FqName("androidx.compose.runtime.internal")

    private val HOTSWAN_BLOCKS_CLASS_ID: ClassId =
      ClassId(RELOAD_PKG, Name.identifier("HotSwanBlocks"))

    private val BLOCK_FOR_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanBlocks"),
      callableName = Name.identifier("blockFor"),
    )

    /** The value-composable prologue consult (see [tryTransformValue]). */
    private val CONSULT_VALUE_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanBlocks"),
      callableName = Name.identifier("consultValue"),
    )

    private val ARRAY_OF_CALLABLE_ID: CallableId = CallableId(
      packageName = FqName("kotlin"),
      callableName = Name.identifier("arrayOf"),
    )

    /** `HotSwanBlocks.recordComposition(key, composer)`, the shell's gate-arming call. */
    private val RECORD_COMPOSITION_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanBlocks"),
      callableName = Name.identifier("recordComposition"),
    )

    private val COMPOSABLE_LAMBDA_FACTORY_CALLABLE_ID: CallableId = CallableId(
      packageName = COMPOSE_INTERNAL_PKG,
      callableName = Name.identifier("composableLambda"),
    )

    private val COMPOSABLE_LAMBDA_CLASS_ID: ClassId =
      ClassId(COMPOSE_INTERNAL_PKG, Name.identifier("ComposableLambda"))

    private val COMPOSER_FQN: FqName = FqName("androidx.compose.runtime.Composer")

    /** `androidx.compose.runtime.Composer`, source of the value adapter's group bracket. */
    private val COMPOSER_CLASS_ID: ClassId =
      ClassId(FqName("androidx.compose.runtime"), Name.identifier("Composer"))

    /**
     * `@androidx.compose.runtime.ReadOnlyComposable`, the marker on the shape Compose deliberately
     * emits with no group (what `CompositionLocal.current` lowers to). The value adapter declines
     * it rather than contradicting that contract from a post-lowering IR pass.
     */
    private val READ_ONLY_COMPOSABLE_FQN: FqName =
      FqName("androidx.compose.runtime.ReadOnlyComposable")

    /** `Composer.startReplaceGroup(key)` (Compose 1.7 and later) and its older name. */
    private const val START_REPLACE_GROUP: String = "startReplaceGroup"
    private const val START_REPLACEABLE_GROUP: String = "startReplaceableGroup"
    private const val END_REPLACE_GROUP: String = "endReplaceGroup"
    private const val END_REPLACEABLE_GROUP: String = "endReplaceableGroup"

    /** The one decline detail shared by both halves of an unresolvable group bracket. */
    private const val BRACKET_UNRESOLVED_DETAIL: String =
      "returns a value, and `Composer.startReplaceGroup`/`endReplaceGroup` (nor the pre-1.7 " +
        "`startReplaceableGroup`/`endReplaceableGroup`) could not be resolved from the Compose runtime on " +
        "this classpath. The value adapter's funKey-keyed group is the ONLY thing the runtime slot gate can " +
        "scope to for this shape, and emitting half a bracket is an unbalanced composer (a hard crash), so " +
        "the whole rewrite is refused — left native."

    private val RELOADABLE_FQN: FqName = FqName("com.skydoves.compose.hotswan.reload.Reloadable")

    /** `@androidx.compose.runtime.Composable`, the candidate marker (see [isAdapterCandidate]). */
    private val COMPOSABLE_FQN: FqName = FqName("androidx.compose.runtime.Composable")

    /** `@ComposableThunk`, the exit-target marker ([ComposableThunkInjector]); blanket skips it. */
    private val COMPOSABLE_THUNK_FQN: FqName = FqName("com.skydoves.compose.hotswan.reload.ComposableThunk")

    /**
     * `HotSwanBlocks.blockFor`, the one callee name that marks a body as already carrying a HotSwan
     * adapter (see [bodyReferencesAdapterRuntime]). Compose's own `composableLambda` /
     * `rememberComposableLambda` are deliberately not included: Compose lowers every non-inline
     * `@Composable` lambda argument to them.
     */
    private const val BLOCK_FOR: String = "blockFor"

    private const val START_RESTART_GROUP: String = "startRestartGroup"
    private const val END_RESTART_GROUP: String = "endRestartGroup"
    private const val END_TO_MARKER: String = "endToMarker"

    /** Group ends the early-exit rewrite keeps: all but the restart close and `endToMarker`. */
    private val OTHER_GROUP_ENDS: List<String> = listOf(
      END_REPLACE_GROUP,
      END_REPLACEABLE_GROUP,
      "endMovableGroup",
      "endReusableGroup",
      "endNode",
      END_DEFAULTS,
      "endProvider",
      "endProviders",
    )
    private const val SKIP_TO_GROUP_END: String = "skipToGroupEnd"
    private const val IS_TRACE_IN_PROGRESS: String = "isTraceInProgress"

    /**
     * Slotted-defaults admission. On. A `@Composable` / `CompositionLocal`-valued default is
     * adapted by keeping the prefix through `endDefaults()` intact and splicing the shell after it
     * ([slottedDefaultsRegionOf], [extractPostDefaultsUserBody]). When `false` such composables
     * decline with [AdapterSkipReasonCode.COMPOSABLE_DEFAULT_GROUP].
     */
    private const val SLOTTED_DEFAULTS_ADMISSION_ENABLED: Boolean = true

    /**
     * Test-only override of [SLOTTED_DEFAULTS_ADMISSION_ENABLED] (`"true"` / `"false"`; anything
     * else defers to the constant), so both paths stay testable. Not a compiler-plugin option.
     */
    private const val SLOTTED_ADMISSION_OVERRIDE_PROPERTY: String = "hotswan.test.slottedDefaultsAdmission"

    /**
     * Ungrouped slot-writing default admission: the `remember`-valued counterpart of
     * [SLOTTED_DEFAULTS_ADMISSION_ENABLED], through the same keep-in-place splice
     * ([ungroupedSlotWritingRegionOf]). On; the off arm keeps the decline reachable from a test.
     */
    private const val SLOT_WRITING_DEFAULT_ADMISSION_ENABLED: Boolean = true

    /** Test-only override for [SLOT_WRITING_DEFAULT_ADMISSION_ENABLED]; see the slotted one. */
    private const val SLOT_WRITING_ADMISSION_OVERRIDE_PROPERTY: String =
      "hotswan.test.slotWritingDefaultAdmission"

    private fun slotWritingAdmissionEnabled(): Boolean =
      when (System.getProperty(SLOT_WRITING_ADMISSION_OVERRIDE_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> SLOT_WRITING_DEFAULT_ADMISSION_ENABLED
      }

    /**
     * [SLOTTED_DEFAULTS_ADMISSION_ENABLED], or its [SLOTTED_ADMISSION_OVERRIDE_PROPERTY] test
     * override. Read at call time, never cached; same reason as [valueAdmissionEnabled].
     */
    private fun slottedAdmissionEnabled(): Boolean =
      when (System.getProperty(SLOTTED_ADMISSION_OVERRIDE_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> SLOTTED_DEFAULTS_ADMISSION_ENABLED
      }

    /**
     * Value-composable admission ([tryTransformValue]). On. When `false`, value composables decline
     * with [AdapterSkipReasonCode.NON_UNIT_RETURN] and take the full warm restart.
     *
     * The slot gate is armed by `recordComposition` and scoped by `SlotKeyDiffer.captureForKey`,
     * which collects groups whose key is the funKey. Compose gives a value composable no group (its
     * `remember` writes into the caller's group; `RealComposeValueSubjectGateTest`), so the adapter
     * adds one; otherwise `install` would store no baseline and every push would be accepted
     * unchecked. Owning a group also keeps `CompositionShape.ownSlotsAlignWith`'s prefix rule sound
     * and contains a slot divergence inside the value body.
     *
     * Cost: the compiled baseline of every value composable gains one group, so
     * `currentCompoundKeyHash` (and `rememberSaveable` keys) under it differ from a build without
     * HotSwan, consistently from the first composition.
     *
     * Both paths stay testable through [VALUE_ADMISSION_OVERRIDE_PROPERTY].
     */
    private const val VALUE_PROLOGUE_ADMISSION_ENABLED: Boolean = true

    /**
     * Member (dispatch receiver) `@Composable` admission. On. The capture hazard is a property of
     * the body, decided by guard (3), and an `object` receiver has an exact substitute; see
     * [dispatchObjectOf]. Extension and context receivers are governed by
     * [RECEIVER_KEY_ADMISSION_ENABLED]. Testable through [RECEIVER_ADMISSION_OVERRIDE_PROPERTY].
     */
    private const val RECEIVER_ADMISSION_ENABLED: Boolean = true

    /**
     * Early-return admission. On. A `@Composable` that returns early is adapted by rewriting its
     * early exits ([stripEarlyExitCleanups]) instead of declining with
     * [AdapterSkipReasonCode.EARLY_RETURN_GROUP_EXIT]. `-Dhotswan.test.earlyReturnAdmission=false`
     * restores the decline, as the kill switch.
     */
    private const val EARLY_RETURN_ADMISSION_ENABLED: Boolean = true

    private const val EARLY_RETURN_ADMISSION_OVERRIDE_PROPERTY: String = "hotswan.test.earlyReturnAdmission"

    private fun earlyReturnAdmissionEnabled(): Boolean =
      when (System.getProperty(EARLY_RETURN_ADMISSION_OVERRIDE_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> EARLY_RETURN_ADMISSION_ENABLED
      }

    /**
     * Test-only override of [RECEIVER_ADMISSION_ENABLED], with the same mechanism and rules as
     * [VALUE_ADMISSION_OVERRIDE_PROPERTY]: read at call time, `"true"` / `"false"` only, absent
     * defers to the constant, and never a compiler-plugin option.
     */
    private const val RECEIVER_ADMISSION_OVERRIDE_PROPERTY: String = "hotswan.test.receiverAdmission"

    /** [RECEIVER_ADMISSION_ENABLED], or its [RECEIVER_ADMISSION_OVERRIDE_PROPERTY] test override. */
    private fun receiverAdmissionEnabled(): Boolean =
      when (System.getProperty(RECEIVER_ADMISSION_OVERRIDE_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> RECEIVER_ADMISSION_ENABLED
      }

    /** Parent-chain walk bound in [addressableReceiverClassOf]. */
    private const val MAX_RECEIVER_PARENT_HOPS: Int = 64

    /**
     * Extension and context `@Composable` admission. On. Separate from [RECEIVER_ADMISSION_ENABLED]
     * because it rests on different facts (the receiver token in the key, and threading the
     * receiver as a block parameter). The key formula itself is not behind this switch, since two
     * other builds re-derive it; turning this off only restores the decline.
     */
    private const val RECEIVER_KEY_ADMISSION_ENABLED: Boolean = true

    /**
     * Test-only override of [RECEIVER_KEY_ADMISSION_ENABLED], with the same mechanism and rules as
     * [RECEIVER_ADMISSION_OVERRIDE_PROPERTY]: read at call time, `"true"` / `"false"` only, absent
     * defers to the constant, and never a compiler-plugin option.
     */
    private const val RECEIVER_KEY_ADMISSION_OVERRIDE_PROPERTY: String = "hotswan.test.receiverKeyAdmission"

    /** [RECEIVER_KEY_ADMISSION_ENABLED], or its [RECEIVER_KEY_ADMISSION_OVERRIDE_PROPERTY] test override. */
    private fun receiverKeyAdmissionEnabled(): Boolean =
      when (System.getProperty(RECEIVER_KEY_ADMISSION_OVERRIDE_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> RECEIVER_KEY_ADMISSION_ENABLED
      }

    /** `bareTpTokenOrFq`'s shared fallback token, which establishes no identity. */
    private const val UNINDEXABLE_TYPE_PARAM_TOKEN: String = "?"

    /**
     * Test-only override of [VALUE_PROLOGUE_ADMISSION_ENABLED] (`"true"` / `"false"`; anything else
     * defers to the constant), so both paths stay testable. Not a compiler-plugin option.
     */
    private const val VALUE_ADMISSION_OVERRIDE_PROPERTY: String = "hotswan.test.valueGroupAdmission"

    /**
     * [VALUE_PROLOGUE_ADMISSION_ENABLED], or its [VALUE_ADMISSION_OVERRIDE_PROPERTY] test override.
     * Read at call time, never cached: the plugin's classes are loaded once per test JVM (the
     * harness's plugin classpath resolves parent-first onto the test loader), so a value captured
     * at class init would pin whichever test ran first.
     */
    private fun valueAdmissionEnabled(): Boolean =
      when (System.getProperty(VALUE_ADMISSION_OVERRIDE_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> VALUE_PROLOGUE_ADMISSION_ENABLED
      }

    /**
     * `Composer.startDefaults()` / `endDefaults()`: the slotted default group Compose opens only
     * for a `@Composable` / `CompositionLocal`-valued default (`= viewModel()`,
     * `= LocalX.current`); static defaults emit neither. The `$default` lift must never cross this
     * group (moving a slotted group re-keys slots), so the slotted shape never takes the lift: it
     * takes the keep-in-place splice after `endDefaults()` ([slottedDefaultsRegionOf]) or declines
     * with [AdapterSkipReasonCode.COMPOSABLE_DEFAULT_GROUP].
     */
    private const val START_DEFAULTS: String = "startDefaults"
    private const val END_DEFAULTS: String = "endDefaults"

    /**
     * `androidx.compose.runtime.sourceInformation(composer, "...")`, the groupless source-info
     * marker the source-information-enabled lowering wraps into one block with `startDefaults()`
     * (see [isDefaultsGroupOpen]).
     */
    private const val SOURCE_INFORMATION: String = "sourceInformation"

    /** The local `var $composer` Compose introduces at the top of a lowered restartable body. */
    private const val COMPOSER_LOCAL_NAME: String = "\$composer"

    /**
     * The local `var $dirty` Compose introduces for a skippable lowered body: the skip bitmask
     * (`val $dirty = $changed`). [BaselineRemapper] rewrites a read of it forwarded to a child to
     * `0`, so a skippable composable that forwards it can be adapted.
     */
    private const val DIRTY_LOCAL_NAME: String = "\$dirty"

    /** Arity above 10, skippable: Compose's second skip-mask local (`val $dirty1 = $changed1`). */
    private const val DIRTY1_LOCAL_NAME: String = "\$dirty1"

    /**
     * `androidx.compose.runtime.cache(invalid, block)`, the composer-explicit intrinsic every
     * lowered `remember` (and every memoised lambda) becomes. See [composerCacheInvalidArgIndex].
     */
    private const val COMPOSER_CACHE: String = "cache"

    /** `Composer.cache`'s invalidation-predicate parameter. */
    private const val PARAM_INVALID: String = "invalid"

    /** Compose's change probe for a stable type (structural `!=` against the remembered slot). */
    private const val COMPOSER_CHANGED: String = "changed"

    /** The primitives `Composer.changed` has an overload of its own for. */
    private val PRIMITIVE_FQNS: Set<String> = setOf(
      "kotlin.Int",
      "kotlin.Long",
      "kotlin.Float",
      "kotlin.Double",
      "kotlin.Boolean",
      "kotlin.Char",
      "kotlin.Short",
      "kotlin.Byte",
    )

    /** Compose's change probe for an unstable parameter type (referential). */
    private const val COMPOSER_CHANGED_INSTANCE: String = "changedInstance"

    /** The lowered `a == b` intrinsic a folded `ParamState` test compares through. */
    private const val EQEQ_NAME: String = "EQEQ"

    /** `kotlin.Int.and`, the other half of that test. */
    private const val INT_AND_NAME: String = "and"

    /** `kotlin.Boolean.or`; see [booleanOrFn] for why it may not be `||`. */
    private const val BOOLEAN_OR: String = "or"

    /** Compose packs one `ParamState` per parameter in 3 bits... */
    private const val COMPOSE_BITS_PER_SLOT: Int = 3

    /** ...`0b111` wide... */
    private const val PARAM_STATE_MASK: Int = 0b111

    /** ...with `Different` = `0b010`, the only state a memo-invalidation test checks... */
    private const val PARAM_STATE_DIFFERENT: Int = 0b010

    /** ...and 10 per `$changed` word (bit 0 is the force flag), continued by `$changed1`. */
    private const val COMPOSE_SLOTS_PER_INT: Int = 10

    /** The low state bit of every parameter slot of a `$changed` word: bits 1, 4, ..., 28. */
    private const val PARAM_STATE_LOW_BITS: Int = 0x12492492

    /**
     * [mask] with every `ParamState.Static` slot (`0b11` in its two state bits) rewritten: to
     * `Different` (`0b10`) where [lambdaLowBits] marks a `@Composable` lambda, to Uncertain
     * (`0b00`) everywhere else. `mask and (mask ushr 1) and LOW` marks each Static slot's low bit;
     * `* 3` widens a value slot's mark to both bits (slots are three bits apart, so nothing
     * carries). Pure; see `unstaticChangedArgs`.
     */
    internal fun unstaticChangedMask(mask: Int, lambdaLowBits: Int = 0): Int {
      val statics = mask and (mask ushr 1) and PARAM_STATE_LOW_BITS
      return mask and (((statics and lambdaLowBits.inv()) * 3) or (statics and lambdaLowBits)).inv()
    }

    /** Which word a `$changed...` mask is (`$changed` 0, `$changed1` 1, ...), else null. */
    private fun changedMaskWordOf(name: String): Int? {
      if (!name.startsWith(PARAM_CHANGED)) return null
      val suffix = name.substring(PARAM_CHANGED.length)
      if (suffix.isEmpty()) return 0
      return if (suffix.all { it.isDigit() }) suffix.toIntOrNull() else null
    }

    /**
     * [callee]'s parameters in the order Compose numbers their `$changed` slots, as far as it is
     * known: the extension receiver, then the value parameters (the dispatch receiver follows them,
     * so it moves nothing). `RealComposeStaticLibraryArgumentTest` pins both receivers. Null for a
     * callee with context parameters, whose position is not established: every Static slot of its
     * masks then becomes Uncertain, which claims nothing.
     */
    private fun changedSlotsOf(callee: IrSimpleFunction): List<IrValueParameter>? {
      if (callee.parameters.any { it.kind == IrParameterKind.Context }) return null
      return callee.parameters.filter { it.kind == IrParameterKind.ExtensionReceiver } + callee.hotswanSourceValueParams()
    }

    /** The low state bit of each `@Composable`-lambda value parameter's slot in word [word]. */
    private fun lambdaLowBits(slots: List<IrValueParameter>?, word: Int): Int {
      if (slots == null) return 0
      var bits = 0
      val first = word * COMPOSE_SLOTS_PER_INT
      for (s in first until minOf(slots.size, first + COMPOSE_SLOTS_PER_INT)) {
        // Value parameters only: the interpreted call bakes `Different` for threaded content, never
        // a receiver.
        if (slots[s].kind == IrParameterKind.Regular && slots[s].type.isLoweredComposableLambda()) {
          bits = bits or (1 shl (COMPOSE_BITS_PER_SLOT * (s - first) + 1))
        }
      }
      return bits
    }

    /** Unstatic rewrite kill switch: `-Dhotswan.test.unstaticChanged=false` keeps every mask. */
    private fun unstaticChangedEnabled(): Boolean = System.getProperty("hotswan.test.unstaticChanged") != "false"

    private const val PARAM_KEY: String = "key"
    private const val PARAM_BASELINE: String = "baseline"
    private const val PARAM_TRACKED: String = "tracked"
    private const val PARAM_BLOCK: String = "block"
    private const val PARAM_CHANGED: String = "\$changed"

    /** Arity above 9: Compose's second changed-mask parameter (one Int holds about 10 slots). */
    private const val PARAM_CHANGED1: String = "\$changed1"

    /** Compose's default-argument bitmask parameter (present iff a parameter has a default). */
    private const val PARAM_DEFAULT: String = "\$default"
  }
}
