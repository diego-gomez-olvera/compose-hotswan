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
import org.jetbrains.kotlin.descriptors.DescriptorVisibility
import org.jetbrains.kotlin.descriptors.InlineClassRepresentation
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrElementBase
import org.jetbrains.kotlin.ir.builders.IrBlockBodyBuilder
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.irAs
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irCallOp
import org.jetbrains.kotlin.ir.builders.irEqeqeq
import org.jetbrains.kotlin.ir.builders.irEquals
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irIs
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irReturnUnit
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithVisibility
import org.jetbrains.kotlin.ir.declarations.IrExternalPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrTypeParameter
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBreakContinue
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrClassReference
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrEnumConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFieldAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionReference
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrMemberAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrPropertyReference
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetEnumValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrEnumEntrySymbol
import org.jetbrains.kotlin.ir.symbols.IrReturnTargetSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.IrTypeSubstitutor
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.types.impl.makeTypeProjection
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.isNullableAny
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.types.isSubtypeOfClass
import org.jetbrains.kotlin.ir.types.isUnsignedType
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.types.starProjectedType
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.companionObject
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.defaultValueForType
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.platform.konan.isNative
import org.jetbrains.kotlin.types.Variance
import java.io.File

/**
 * Generates the bridge that lets an interpreted body call a real compiled `@Composable` (one with its own
 * `remember` and emissions), threading the composer so state is preserved.
 *
 * Kotlin forbids calling a `@Composable` from a non-`@Composable` context, and the interpreter block is a
 * plain `(Any?, Composer, Int) -> Any?` lambda. So the runtime declares
 * `HotSwanComposableThunks.invokeComposable(id, args, c, changed)` with a no-op body, and this pass replaces
 * that body after Compose lowering with a lowered dispatch, the same call shape the Compose compiler emits
 * at every call site:
 * ```
 * // for each @ComposableThunk-annotated @Composable, e.g. `Label(text: String)`:
 * if (id == <hotswanFunKey(Label)>) Label(args[0] as String, c, 0)
 * ```
 * Leaf thunks go to `invokeComposable` with arguments cast back to their declared types. Thunks taking a
 * `@Composable () -> Unit` content lambda (lowered to `Function2<Composer,Int,Unit>`) go to
 * `invokeComposableWithContent`, and the interpreter's content lambda, built in that lowered shape, is
 * passed straight through. The dispatch id is [composableFunKey], identical to the runtime's
 * `hotswanFunKey(...)`.
 *
 * Runs inside [InterpreterIrGenerationExtension.generate], always after Compose IR lowering (the
 * `-Xcompiler-plugin-order` edge on Kotlin/Native), so targets already carry `$composer`/`$changed`. Each
 * bridge is filled independently; if `kotlin.Array.get` is unavailable, or both bridges and every registrar
 * are absent, nothing is transformed.
 *
 * The pass also fills every `@HotSwanExitRegistrarFn` registrar in the module with
 * `HotSwanExitRegistry.register…(<key>) { … }` per eligible target, so an interpreter in another module can
 * reach these composables through the runtime registry (registered invokers win; unregistered ids fall
 * back to the bridge). Each module fills its own registrar, since the compiler cannot rewrite a
 * dependency's. Filled registrars are listed in `<module>/build/generated/hotswan-v2/exit-registrars.json`
 * for the startup aggregator.
 *
 * [inject] returns the functions it claims (bridges, registrars, dispatched thunks), so the caller keeps
 * the reload prologue out of them.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class ComposableThunkInjector(
  private val pluginContext: IrPluginContext,
  /** The compile's diagnostics, from the registrar's configuration. */
  private val messageCollector: MessageCollector,
  /**
   * kotlinc's class output directory (`JVMConfigurationKeys.OUTPUT_DIRECTORY`), a fallback anchor for the
   * exit-registrar manifest when the registrar's IR source path is unavailable. Null on Kotlin/Native, which
   * emits a klib and has no class directory; the manifest then anchors off the registrar's source file.
   */
  private val outputDirectory: File? = null,
  /**
   * Blanket EXIT collection (threaded from `reloadAdapterBlanket`): every `@Composable` that passes
   * [isEligibleThunk] becomes an EXIT target without a `@ComposableThunk` marker, so interpreted bodies can
   * call real app children. Blanket-discovered targets skip quietly; hand-marked ones still warn. A
   * composable can be both a reloadable subject and an EXIT under the same funKey.
   */
  private val blanket: Boolean = false,
  /** Replaces the module's `build/` for the exit-registrar manifest; `null` keeps the source-path anchor. */
  private val sidecarBuildDir: File? = null,
) {

  /** `kotlin.Array<Any?>.get(index): Any?`, for `args[i]` in the generated dispatch, else null (no-op). */
  private val arrayGetFn: IrSimpleFunctionSymbol? =
    pluginContext.irBuiltIns.arrayClass.owner.functions.firstOrNull { fn ->
      fn.name.asString() == "get" && fn.parameters.count { it.kind == IrParameterKind.Regular } == 1
    }?.symbol

  /**
   * `kotlin.Array.size` getter (`args.size`, the runtime `argCount`), which discriminates the positional
   * prefix ladder of the curated invokers; else null (prefix-variable entries are skipped at resolution).
   */
  private val arraySizeGetter: IrSimpleFunctionSymbol? =
    pluginContext.irBuiltIns.arrayClass.owner.properties
      .firstOrNull { it.name.asString() == "size" }?.getter?.symbol

  /** `HotSwanExitRegistry` (the runtime `object`), else null (registrars are left as no-ops). */
  private val exitRegistryObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_EXIT_REGISTRY_CLASS_ID)

  /** `HotSwanExitRegistry.register(id, invoker: HotSwanExitInvoker)`, else null (leaf registrations skipped). */
  private val registerFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(REGISTER_CALLABLE_ID).firstOrNull()

  /** `HotSwanExitRegistry.registerContent(id, invoker: HotSwanExitContentInvoker)`, else null. */
  private val registerContentFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(REGISTER_CONTENT_CALLABLE_ID).firstOrNull()

  /**
   * `HotSwanExitRegistry.registerMultiContent(id, invoker)` (op 37), else null. On an older runtime the
   * multi-content fills are skipped and op-37 streams are rejected at install time, never a crash.
   */
  private val registerMultiContentFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(REGISTER_MULTI_CONTENT_CALLABLE_ID).firstOrNull()

  /** `HotSwanExitRegistry.registerScoped2Content(id, invoker)` (op 40), else null (same degradation). */
  private val registerScoped2ContentFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(REGISTER_SCOPED2_CONTENT_CALLABLE_ID).firstOrNull()

  /**
   * `HotSwanExitRegistry.registerScopedContent(id, invoker)` (op 18), else null. On an older runtime scoped
   * fills are skipped with one info log, never a build failure (the `registerContent` contract).
   */
  private val registerScopedContentFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(REGISTER_SCOPED_CONTENT_CALLABLE_ID).firstOrNull()

  /** `HotSwanCompositionLocalRegistry` (runtime `object`), else null (composition-local fills skipped). */
  private val compositionLocalRegistryObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_CL_REGISTRY_CLASS_ID)

  /** `HotSwanCompositionLocalRegistry.register(id: Int, local: CompositionLocal<*>)`, else null. */
  private val compositionLocalRegisterFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(CL_REGISTER_CALLABLE_ID).firstOrNull()

  /** `HotSwanGetterRegistry` (runtime `object`), else null (theme-getter fills skipped). */
  private val getterRegistryObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_GETTER_REGISTRY_CLASS_ID)

  /** `HotSwanGetterRegistry.register(id: Int, getter: (Any?) -> Any?)`, else null. */
  private val getterRegisterFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(GETTER_REGISTER_CALLABLE_ID).firstOrNull()

  /** `androidx.compose.runtime.CompositionLocal`, the supertype every registered local val must conform to. */
  private val compositionLocalClass: IrClassSymbol? =
    pluginContext.referenceClass(COMPOSITION_LOCAL_CLASS_ID)

  /**
   * The runtime's `HotSwanDefaultOmitted` sentinel `object`. When present, invokers for targets with
   * defaulted parameters compute the `$default` mask at runtime from sentinel identity: for each defaulted
   * slot, `args[i] === HotSwanDefaultOmitted` sets the mask bit and passes a dead placeholder, so the
   * callee's own default initializer runs natively. When absent (an older runtime), invokers fall back to
   * `mask = 0`, requiring every argument; never a build failure.
   */
  private val defaultOmittedObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_DEFAULT_OMITTED_CLASS_ID)

  /** `kotlin.Int.or(Int)`, the OR accumulator for the runtime `$default` mask words, else null (mask = 0). */
  private val intOrFn: IrSimpleFunctionSymbol? =
    pluginContext.irBuiltIns.intClass.owner.functions.firstOrNull { fn ->
      fn.name.asString() == "or" &&
        fn.parameters.count { it.kind == IrParameterKind.Regular } == 1 &&
        fn.parameters.first { it.kind == IrParameterKind.Regular }
          .type.classOrNull == pluginContext.irBuiltIns.intClass
    }?.symbol

  /**
   * `HotSwanFunctionRegistry` (runtime `object`, `register(id, fn: (Array<Any?>) -> Any?)`), else null
   * (curated Modifier-factory fills skipped, logged once).
   */
  private val functionRegistryObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_FN_REGISTRY_CLASS_ID)

  /** `HotSwanFunctionRegistry.register(id: Int, fn: (Array<Any?>) -> Any?)`, else null. */
  private val functionRegisterFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(FN_REGISTER_CALLABLE_ID).firstOrNull()

  /**
   * `HotSwanValueExitRegistry` (runtime `object`, `register(id, invoker: (Array<Any?>, Composer, Int) ->
   * Any?)`), else null (curated composable value-EXIT fills skipped, logged once).
   */
  private val valueExitRegistryObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_VALUE_EXIT_REGISTRY_CLASS_ID)

  /** `HotSwanValueExitRegistry.register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?)`, else null. */
  private val valueExitRegisterFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(VALUE_EXIT_REGISTER_CALLABLE_ID).firstOrNull()

  /**
   * `HotSwanLambdaRegistry` (runtime `object`, `register(id, factory: (Array<Any?>) -> Any?)`), else null
   * (baseline-lambda registrations skipped, logged once). Stores each eligible non-composable lambda
   * literal under its body fingerprint, so the producer's `[OP_MAKE_LAMBDA, fp, captureCount]` reconstructs
   * the identical baseline lambda.
   */
  private val lambdaRegistryObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_LAMBDA_REGISTRY_CLASS_ID)

  /** `HotSwanLambdaRegistry.register(id: Int, factory: (Array<Any?>) -> Any?)`, else null. */
  private val lambdaRegisterFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(LAMBDA_REGISTER_CALLABLE_ID).firstOrNull()

  /**
   * The one-argument `hotSwanRegisterDomainType(serializer: KSerializer<T>)`, else null (no or an older
   * hotswan-ios, or a non-iOS compile: domain registrations are skipped). Only restore needs registering:
   * saving finds a serializer through `value::class.serializerOrNull()`, but Kotlin/Native has no
   * `name -> KClass` inverse for restore. The two-argument overload only serves cases a compiler pass cannot
   * handle anyway (hand-written serializers, generic `@Serializable` types).
   */
  private val registerDomainTypeFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(REGISTER_DOMAIN_TYPE_CALLABLE_ID)
      .firstOrNull { fn -> fn.owner.parameters.count { it.kind == IrParameterKind.Regular } == 1 }

  /**
   * `true` if [p] is a defaulted source parameter of a Compose-lowered target. After lowering the default
   * expression lives in the body's `$default` prologue and `defaultValue` is null, but
   * `ComposerParamTransformer` copies each parameter with `isAssignable = (defaultValue != null)` first
   * (the prologue has to assign the default), so `isAssignable` is the surviving signal. A hand-lowered
   * test fixture keeps its literal `defaultValue` instead; either signal means the callee's masked prologue
   * can re-initialize the parameter.
   */
  private fun isDefaultedSourceParam(p: IrValueParameter): Boolean =
    p.isAssignable || p.defaultValue != null

  /** Baseline lambdas [fillRegistrar] dropped as not self-contained, for an accurate log count. */
  private var lastFillDroppedLambdas: Int = 0

  /** Omitted-slot shapes dropped by the per-module registration cap (reported in the summary). */
  private var lastOmittedShapesDropped: Int = 0

  /**
   * Same-span synthetic wrappers displaced by the innermost-wins rule, reported in the registrar log so a
   * regression of the Compose memoization collision (see `visitFunctionExpression`) is visible. A non-zero
   * count is expected: it is the number of capturing lambdas Compose memoized.
   */
  private var displacedLambdaWrappers: Int = 0

  /**
   * Capture slots [lambdaCaptureSig] rendered as the enclosing composable's source parameter instead of
   * the [ReloadableAdapterInjector] shell's erased `aK: Any?` (see that function). Reported in the registrar
   * log because the de-erasure changes an id, not any count, so it is otherwise invisible.
   */
  private var deErasedCaptureSlots: Int = 0

  /**
   * `true` if [expr] is a synthetic wrapper sharing its span with the lambda it wraps: a zero-parameter
   * lambda whose single statement returns another [IrFunctionExpression] with the same offsets, which is
   * what Compose's `ComposerLambdaMemoization` emits for `remember(caps) { <lambda> }`. Only feeds the
   * diagnostic count; the innermost-wins traversal is what keeps it out of the registry.
   */
  private fun isSameSpanSyntheticWrapper(expr: IrFunctionExpression): Boolean {
    val fn = expr.function
    if (fn.parameters.any { it.kind == IrParameterKind.Regular }) return false
    val body = fn.body as? IrBlockBody ?: return false
    val only = body.statements.singleOrNull() as? IrReturn ?: return false
    val inner = only.value as? IrFunctionExpression ?: return false
    return inner.startOffset == expr.startOffset && inner.endOffset == expr.endOffset
  }

  /**
   * Drop reasons behind [lastFillDroppedLambdas], split so the log says which gate fired. They are the
   * cost of relocating a body into the registrar's file, so keeping them separate keeps that trade-off
   * visible.
   */
  private var lastFillDroppedUnclosed: Int = 0

  /** Lambdas hoisted into their own file's registration function, and those dropped there ([buildFilePrivateRegistrars]). */
  private var ownFileHoistedLambdas: Int = 0
  private var ownFileDroppedLambdas: Int = 0

  /** File-private composable EXITs registered from their own file ([buildFilePrivateRegistrars]). */
  private var ownFileExits: Int = 0
  private var lastFillDroppedLocalClass: Int = 0
  private var lastFillDroppedFileLocalRef: Int = 0

  /** Which hoist gate rejected the lambda [rebuiltLambda] most recently refused (drives the split counters). */
  private enum class LambdaHoistDrop { UNCLOSED, LOCAL_CLASS, FILE_LOCAL_REF }

  private var lastHoistDrop: LambdaHoistDrop? = null

  /**
   * Every id this pass emitted a `register(...)` call for, by runtime registry, written to
   * `exit-registry-ids.json` by [writeRegistrarManifest]. A stream referencing an unregistered id is
   * rejected at install, and producer/injector parity tests cannot see that because each half is
   * self-consistent; this file allows a build-time diff against the op-stream manifest. Ids are recorded at
   * emission, so a registration dropped later is correctly absent.
   */
  private val registeredIdsByRegistry = LinkedHashMap<String, MutableSet<Int>>()

  private fun recordRegisteredId(registry: String, id: Int) {
    registeredIdsByRegistry.getOrPut(registry) { LinkedHashSet() }.add(id)
  }

  /**
   * Walks [moduleFragment], finds the `invokeComposable` / `invokeComposableWithContent` bridges, the
   * registrars and every eligible thunk, partitions the thunks (leaf vs content) and fills each present
   * bridge and registrar. Returns the claimed set (see the class documentation).
   */
  fun inject(moduleFragment: IrModuleFragment): Set<IrSimpleFunction> {
    if (arrayGetFn == null) return emptySet()
    var invokeComposable: IrSimpleFunction? = null
    var invokeComposableWithContent: IrSimpleFunction? = null
    val registrars = LinkedHashSet<IrSimpleFunction>()
    val thunks = LinkedHashSet<IrSimpleFunction>()
    val blanketComposables = LinkedHashSet<IrSimpleFunction>()
    val compositionLocals = LinkedHashSet<IrProperty>()
    // Enums whose promoted `rememberSaveable(saver = hotswanEnumStateSaver(E.values())) { … }` calls this
    // module carries; each registers a per-enum saver bundle into the function registry.
    val promotedSaverEnums = LinkedHashSet<IrClass>()
    // Every admissible `@Serializable` class declared in this module; each becomes one
    // `hotSwanRegisterDomainType(X.serializer())` line in the registrar (the warm-restart restore seam).
    val serializableDomainTypes = LinkedHashSet<IrClass>()
    // Real constructor calls admitted as registered invokers (`SolidColor(c)`): id -> the called ctor.
    val autoCtors = LinkedHashMap<String, IrConstructor>()
    // Type tests (`x is Foo`, `x !is Foo`, `x as? Foo`) admitted as registered invokers: id -> the type.
    val autoTypeTests = LinkedHashMap<String, IrType>()
    // External EXIT discovery (blanket only): every function declared in this module and every lowered
    // `@Composable` callee its bodies reference. The difference is the set of cross-library composables
    // (`AsyncImage`, `BasicText`, …) an interpreted body can target but no module compile registers: the
    // compiler cannot rewrite a dependency, but it can generate an invoker for it here, where it is on the
    // classpath.
    val moduleDeclared = LinkedHashSet<IrSimpleFunction>()
    val calledComposables = LinkedHashSet<IrSimpleFunction>()
    // Callees some other declaration calls. Every restartable composable calls itself from its own recompose scope
    // (`updateScope { Self(…) }`), so being called at all says nothing about whether anything else can reach it.
    val calledElsewhere = LinkedHashSet<IrSimpleFunction>()
    // Auto-registration collections (blanket only), gathered only inside lowered-@Composable bodies, the
    // one place the producer's op-streams can reference these ids. Keyed by the contract id string so call
    // sites of the same declaration collapse to one registration.
    val autoFactories = LinkedHashMap<String, IrSimpleFunction>()
    // Per auto-factory contract, the sets of supplied source-parameter indices observed at the module's
    // call sites. `TextStyle.copy` has 24 defaulted parameters, so the sentinel ladder (exponential in the
    // defaulted slots before the last supplied one) cannot serve `copy(lineHeight = …)` at any cap; instead
    // the producer keys such a call by its exact omitted-slot set and the registrar emits one static call
    // per shape. See [omittedSlotShapes].
    val observedSuppliedSets = LinkedHashMap<String, MutableSet<Set<Int>>>()
    val autoGetters = LinkedHashMap<String, Pair<IrClass, IrProperty>>()
    val autoSingletonVals = LinkedHashMap<String, AutoSingletonVal>()
    val autoObjects = LinkedHashMap<String, IrClassSymbol>()
    val autoEnumEntries = LinkedHashMap<String, AutoEnumEntry>()
    // Per-call-site specializations of the Metro view-model functions: their reified type arguments are
    // concrete at every site, so one static invoker per (callee, type arguments, supplied shape) can be
    // synthesized before function inlining. Keyed by the mirror id string.
    val metroSpecs = LinkedHashMap<String, MetroVmSpec>()
    // `@Composable` singleton-`val` getters (theme accessors) read inside composable bodies, registered as
    // zero-argument op-14 value EXITs. Keyed like the maps above.
    val autoComposableGetterExits = LinkedHashMap<String, AutoComposableGetterExit>()
    // The argument-carrying counterpart, kept separate so the summary counts each family on its own line.
    val autoComposableArgValueExits = LinkedHashMap<String, AutoComposableGetterExit>()
    // Eligible non-composable lambda literals (`onClick = {}`, a top-level function call), collected inside
    // composable bodies, the one scope the producer's op 19 can reference. Keyed by the body fingerprint
    // string (the producer's `hotswanLambdaFingerprint` input), so repeat visits of the same source lambda
    // collapse to one registration. A per-file source-text cache backs the span read.
    val autoLambdas = LinkedHashMap<String, IrFunctionExpression>()
    val lambdaSourceTextByFile = HashMap<String, String?>()
    moduleFragment.acceptChildrenVoid(object : IrVisitorVoid() {
      /** > 0 while visiting inside a Compose-lowered function (the auto-collection scope gate). */
      private var composableDepth = 0

      /** The file- or class-level function the walk is inside; its local functions and lambdas keep it. */
      private var outerDeclaration: IrSimpleFunction? = null

      override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        moduleDeclared.add(declaration)
        when {
          isBridge(declaration, INVOKE_COMPOSABLE) -> invokeComposable = declaration
          isBridge(declaration, INVOKE_COMPOSABLE_WITH_CONTENT) -> invokeComposableWithContent = declaration
          isRegistrar(declaration) -> registrars.add(declaration)
        }
        // EXIT targets: hand-marked `@ComposableThunk` always, and under [blanket] every `@Composable`.
        // [isEligibleThunk] stays the only admission test for both, so blanket widens discovery, never the
        // admitted shapes.
        if (declaration.annotationsCompat.any { it.type.classFqName == COMPOSABLE_THUNK_FQN }) {
          thunks.add(declaration)
        } else if (blanket && declaration.annotationsCompat.any { it.type.classFqName == COMPOSABLE_FQN }) {
          blanketComposables.add(declaration)
        }
        // Auto-registration scope: a lowered composable's whole subtree, including its lambdas (the
        // content sub-streams the producer also converts).
        val lowered = declaration.parameters.any { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }
        val outer = outerDeclaration
        val nonLocal = runCatching { declaration.parent }.getOrNull().let { it is IrPackageFragment || it is IrClass }
        if (nonLocal) outerDeclaration = declaration
        if (lowered) composableDepth++
        declaration.acceptChildrenVoid(this)
        if (lowered) composableDepth--
        outerDeclaration = outer
      }

      override fun visitProperty(declaration: IrProperty) {
        // Top-level `CompositionLocal<*>` vals (LocalColors, LocalTypography, …) for the registrar fill.
        if (isTopLevelCompositionLocalVal(declaration)) compositionLocals.add(declaration)
        declaration.acceptChildrenVoid(this)
      }

      override fun visitClass(declaration: IrClass) {
        // Every `@Serializable` class declared in this module becomes one
        // `hotSwanRegisterDomainType(X.serializer())` line in the registrar, so a warm restart can rebuild
        // the app's own route and state objects without hand-written registration. Collected by
        // declaration, not by call site: a route type may only be referenced from a `Saver`'s save form,
        // never from a composable body. See [serializableDomainTypeOf].
        serializableDomainTypeOf(declaration)?.let { serializableDomainTypes.add(it) }
        declaration.acceptChildrenVoid(this)
      }

      override fun visitCall(expression: IrCall) {
        // External EXIT discovery: collect Compose-lowered callees (those with a `$composer` parameter,
        // which also skips a JVM-jar dependency `@Composable` that resolves in its unlowered metadata
        // shape). Module-declared callees are subtracted after the walk.
        if (blanket) {
          val callee = expression.symbol.owner
          if (callee.parameters.any { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) {
            calledComposables.add(callee)
            if (callee != outerDeclaration) calledElsewhere.add(callee)
          }
          // Auto-registration of factory callees, singleton `val` reads and member-getter reads. All mirror
          // the producer's admission guards; a divergence only leaves an id unregistered (the stream is
          // rejected at install), never a wrong call.
          if (composableDepth > 0) {
            if (isAutoRegisterableFactory(callee)) {
              registeredContractIdString(callee)?.let {
                autoFactories.putIfAbsent(it, callee)
                // Record which source parameters this call site supplies (the omitted set is the
                // complement). Recorded for every admitted call, not only beyond-cap ones: the registrar
                // may register a superset of what the producer emits (a spare id is dead code), never a
                // subset, which keeps the two halves safe without sharing the cap.
                suppliedSourceParamIndices(callee, expression)
                  ?.let { s -> observedSuppliedSets.getOrPut(it) { LinkedHashSet() }.add(s) }
              }
            }
            metroVmSpecOf(expression)?.let { metroSpecs.putIfAbsent(it.idString, it) }
            autoSingletonValEntry(expression)?.let { autoSingletonVals.putIfAbsent(it.idString, it) }
            // A `Res.string.foo` / `Res.drawable.foo` accessor read: an extension `val` on a generated
            // object, registered through the same auto-singleton path and op-13 registry.
            resAccessorEntry(expression)?.let { autoSingletonVals.putIfAbsent(it.idString, it) }
            autoGetterEntry(callee)?.let { (cls, prop) ->
              autoGetters.putIfAbsent("${cls.fqNameWhenAvailable!!.asString()}.${prop.name.asString()}", cls to prop)
            }
            // A `@Composable` theme accessor (`AppTheme.colors`) becomes a zero-argument op-14 value EXIT.
            // The `$composer` parameter keeps it disjoint from every collector above.
            autoComposableGetterExitEntry(expression)
              ?.let { autoComposableGetterExits.putIfAbsent(it.idString, it) }
            // A consumed CompositionLocal, collected at its `.current` call site. The declaration walk
            // only sees this module's locals, while the producer emits op 10 for any consumed local, so a
            // cross-library `LocalClipboardManager.current` would otherwise reference an id nothing
            // registers. The registrar references the foreign public val directly (a linkable public
            // top-level symbol), so no module ownership is needed.
            consumedCompositionLocalProperty(expression)?.let { compositionLocals.add(it) }
            promotedSaverEnum(expression)?.let { promotedSaverEnums.add(it) }
            // The function counterpart (`isSystemInDarkTheme()`, `topInsetPadding()`), in the same map on
            // purpose: the `(#fn)` id formula is disjoint from the getter's `()`, so first-wins holds within
            // each family and no collision across them is possible, even when a package declares both
            // `@Composable val foo` and `@Composable fun foo()`.
            autoComposableZeroArgFnExitEntry(expression)
              ?.let { autoComposableGetterExits.putIfAbsent(it.idString, it) }
            // The argument-carrying counterpart: one entry per call shape, keyed by the declared signature
            // and the omitted slots, so two shapes of one function never share an invoker.
            autoComposableArgValueExitEntry(expression)
              ?.let { autoComposableArgValueExits.putIfAbsent(it.idString, it) }
          }
        }
        expression.acceptChildrenVoid(this)
      }

      override fun visitConstructorCall(expression: IrConstructorCall) {
        // Mirrors the producer's `ctorCallOps` admission. A spare registration is dead code and a missing
        // one is a stream rejected at install, so the mirror is permissive on call-shape checks (the
        // producer also requires every argument to be supplied and pushable, which registration does not).
        if (blanket && composableDepth > 0) {
          autoCtorEntry(expression)?.let { (id, ctor) -> autoCtors.putIfAbsent(id, ctor) }
        }
        expression.acceptChildrenVoid(this)
      }

      override fun visitTypeOperator(expression: IrTypeOperatorCall) {
        // The producer's `typeOperatorOps` mirror: every type test in a composable body gets its invoker.
        if (blanket && composableDepth > 0) {
          autoTypeTestEntry(expression)?.let { (id, type) -> autoTypeTests.putIfAbsent(id, type) }
        }
        expression.acceptChildrenVoid(this)
      }

      override fun visitGetObjectValue(expression: IrGetObjectValue) {
        // An `object` instance push inside a composable body: register the zero-argument invoker.
        if (blanket && composableDepth > 0) {
          val cls = expression.symbol.owner
          val fq = cls.fqNameWhenAvailable?.asString()
          // `kotlin.Unit` registers too: the producer pushes it in argument position (the key of
          // `LaunchedEffect(Unit)`).
          if (cls.kind == ClassKind.OBJECT && fq != null && isAutoVisible(cls)) {
            autoObjects.putIfAbsent("$fq()", cls.symbol)
          }
        }
        expression.acceptChildrenVoid(this)
      }

      override fun visitGetEnumValue(expression: IrGetEnumValue) {
        // An enum-entry push inside a composable body: register the zero-argument invoker.
        if (blanket && composableDepth > 0) {
          val entry = expression.symbol.owner
          val enumClass = entry.parent as? IrClass
          val fq = enumClass?.fqNameWhenAvailable?.asString()
          if (enumClass != null && fq != null && isAutoVisible(enumClass)) {
            autoEnumEntries.putIfAbsent(
              "$fq.${entry.name.asString()}()",
              AutoEnumEntry(entry.symbol, enumClass.defaultType),
            )
          }
        }
        expression.acceptChildrenVoid(this)
      }

      override fun visitFunctionExpression(expression: IrFunctionExpression) {
        // A non-composable lambda literal in a composable body is registered under its body fingerprint
        // (captures rebound to `args[i]`). ComposerParamTransformer leaves such lambdas alone, so their
        // source offsets match what the pre-lowering producer sees.
        //
        // Descend first, so the innermost expression at a span claims the fingerprint. Compose's
        // memoization wraps lambdas in `remember { <lambda> }` and gives the wrapper the same offsets;
        // registering the wrapper (a factory returning `Function0<Function0<Unit>>`) instead of the lambda
        // passes every check and leaves the button doing nothing. Two source lambdas never share a span, so
        // innermost-wins only displaces synthetic wrappers (see `RealComposeMemoizationWrapperTest`).
        expression.acceptChildrenVoid(this)
        if (blanket && composableDepth > 0 && lambdaRegisterFn != null) {
          lambdaFingerprintOf(expression, lambdaSourceTextByFile)?.let { fp ->
            val displaced = autoLambdas.putIfAbsent(fp, expression) != null
            if (displaced && isSameSpanSyntheticWrapper(expression)) displacedLambdaWrappers++
          }
        }
      }
    })

    // No bridge and no registrar in this module: nothing to do.
    if (invokeComposable == null && invokeComposableWithContent == null && registrars.isEmpty()) return emptySet()

    // Partition the eligible thunks by whether they take a `@Composable () -> Unit` content lambda
    // (lowered to a `Function2<Composer,Int,Unit>` parameter): content thunks go to
    // `invokeComposableWithContent`, the rest to `invokeComposable` with typed arguments. A content thunk
    // can only be dispatched through the content bridge (there is no content to pack into `args`), so the
    // two stay disjoint. Blanket-discovered composables pass the same guard but skip quietly.
    val candidates = LinkedHashSet(thunks).apply { addAll(blanketComposables) }
    // A file-private composable an op-stream calls is registered from its own file under a salted id, never
    // from the registrar's file or the bridges, which cannot link it. Only one that another declaration
    // calls ([calledElsewhere], not just its own recompose scope) qualifies: a private composable nothing
    // else calls (most `@Preview`s) can never be reached, and registering it would cost a lambda and a
    // startup `register` call and keep it alive past dead-code removal. An edit adding the first call is
    // delivered as a delta.
    val filePrivateExits = FilePrivateExits(
      candidates.filter {
        isFilePrivate(it) && it in calledElsewhere && isEligibleThunk(it, warnOnSkip = false, allowFilePrivate = true)
      },
    )
    // A hand-marked file-private thunk its own file registers is not "skipped", so the module pass does not say so.
    val eligible = candidates.filter { isEligibleThunk(it, warnOnSkip = it in thunks && it !in filePrivateExits.all) }
    val (contentLikeThunks, plainThunks) = eligible.partition { hasContentLambdaParam(it) }
    // Split content-taking thunks by content shape: plain `Function2` content keeps the op-6 fills
    // (`registerContent` and the bridge), while scoped `Function3<ScopeT,…>` content (`BoxScope.() -> Unit`,
    // `(T) -> Unit`) goes only to `registerScopedContent` (op 18), since a scoped callee can never be fed
    // from the bridge's `Function2` slot. Eligibility already guarantees exactly one content parameter of
    // one of those shapes. Multi-content thunks (op 37) are split off first, because [contentParamOf] only
    // handles a single content parameter.
    val (multiContentThunks, singleContentLike) =
      contentLikeThunks.partition { t -> t.parameters.count { isContentLambdaParam(it) } > 1 }
    val (scoped2ContentThunks, singleContentLike2) =
      singleContentLike.partition { isScoped2ContentShape(contentParamOf(it)) }
    val (scopedContentThunks, contentThunks) =
      singleContentLike2.partition { isScopedContentShape(contentParamOf(it)) }
    // A content thunk whose content parameter is itself defaulted is also leaf-dispatchable: when a call
    // site omits the content, the producer emits the leaf form with the sentinel in the content position,
    // and the invoker's runtime `$default` mask makes the callee run its own default content. Gated on the
    // sentinel being resolvable. The content fills below are unchanged, so the same funKey lands in both
    // maps. Scoped content thunks, including arity-2 ones, take the same leaf form: the sentinel replaces
    // the content slot entirely, and op 9 reads only the leaf map, so a thunk registered only under
    // `registerScoped2Content` would install and render nothing.
    val omittableContentThunks = if (defaultOmittedObject == null || intOrFn == null) {
      emptyList()
    } else {
      (contentThunks + scopedContentThunks + scoped2ContentThunks).filter { t ->
        t.parameters.any { it.name.asString().startsWith(PARAM_DEFAULT) } &&
          isDefaultedSourceParam(contentParamOf(t))
      }
    }
    val leafDispatchThunks = plainThunks + omittableContentThunks

    // External EXIT admission. The producer emits an EXIT op for any called `@Composable`, including a
    // cross-library one (`coil3.compose.AsyncImage`) no module compile registers, which would resolve to
    // nothing at dispatch and render blank. Register an invoker for every eligible external callee in
    // this module's registrar, since the callee is on this classpath. Same funKey formula and invoker
    // machinery ([buildInvokerLambda]/[buildComposableCall] are parameter-driven), so the runtime
    // `$default` mask serves omitted-default sentinels for external callees exactly as for local ones.
    val externalEligible = calledComposables
      .filter { it !in moduleDeclared }
      .filter { isEligibleExternalExit(it) }
    val (externalContentLike, externalLeaf) = externalEligible.partition { hasContentLambdaParam(it) }
    // The same content-shape split as the module-local partition; Box, Column and Row land in the scoped
    // list.
    val (externalMultiContent, externalSingleContentLike) =
      externalContentLike.partition { t -> t.parameters.count { isContentLambdaParam(it) } > 1 }
    val (externalScoped2Content, externalSingleContentLike2) =
      externalSingleContentLike.partition { isScoped2ContentShape(contentParamOf(it)) }
    val (externalScopedContent, externalContent) =
      externalSingleContentLike2.partition { isScopedContentShape(contentParamOf(it)) }
    // The same omittable-content widening as the module-local rule above.
    val externalOmittableContent = if (defaultOmittedObject == null || intOrFn == null) {
      emptyList()
    } else {
      (externalContent + externalScopedContent + externalScoped2Content).filter { t ->
        t.parameters.any { it.name.asString().startsWith(PARAM_DEFAULT) } &&
          isDefaultedSourceParam(contentParamOf(t))
      }
    }
    val externalLeafExits = externalLeaf + externalOmittableContent

    val claimed = LinkedHashSet<IrSimpleFunction>()
    invokeComposable?.let { target ->
      fillDispatch(target, leafDispatchThunks, contentParam = null)
      claimed.add(target)
      claimed.addAll(leafDispatchThunks) // claimed so the reload prologue leaves these EXIT targets untouched
      info(
        "generated real-@Composable EXIT dispatch into `invokeComposable` for " +
          "${leafDispatchThunks.size} leaf composable thunk(s)" +
          (if (omittableContentThunks.isEmpty()) "" else " (incl. ${omittableContentThunks.size} omittable-content)"),
      )
    }
    invokeComposableWithContent?.let { target ->
      val contentParam = target.parameters.firstOrNull { isContentLambdaParam(it) }
      if (contentParam == null) {
        // The runtime declares the bridge with a shape this compiler does not recognize: a compiler/runtime
        // version skew. Every content-lambda EXIT is dropped, so reloads touching a composable that takes
        // `content: @Composable () -> Unit` would silently do nothing.
        blackout(
          "the HotSwan runtime's `invokeComposableWithContent` bridge has no content-lambda parameter — " +
            "content (nested-@Composable) EXIT dispatch was SKIPPED entirely, so hot-reloading any " +
            "composable that takes a `content: @Composable () -> Unit` slot will do nothing. This is a " +
            "HotSwan compiler/runtime version skew, not something to fix in your code — align the HotSwan " +
            "runtime with the compiler plugin version.",
        )
      } else {
        fillDispatch(target, contentThunks, contentParam)
        claimed.add(target)
        claimed.addAll(contentThunks)
        info(
          "generated nested-@Composable (content-lambda) EXIT dispatch into " +
            "`invokeComposableWithContent` for ${contentThunks.size} composable thunk(s)",
        )
      }
    }

    // Also fill every `@HotSwanExitRegistrarFn` registrar in this module with EXIT invokers stored in
    // `HotSwanExitRegistry`, so an interpreter in another module reaches a `@Composable` compiled here.
    // Matched by marker, so each consumer module fills its own registrar with its own thunks. There is one
    // registrar per module; filling all found is defensive. Kept alongside the bridge fill: registered
    // invokers win and unregistered ids fall back to the bridge.
    if (registrars.isNotEmpty()) {
      if (exitRegistryObject == null) {
        // Total EXIT blackout: every registrar would stay empty, `HotSwanExitRegistry.lookup(id)` returns
        // null for every id, and a hot reload "succeeds" while changing nothing. Nothing downstream can
        // detect an empty registrar, so it has to be reported here.
        blackout(
          "`HotSwanExitRegistry` object absent from this module's classpath — the ${registrars.size} " +
            "`@HotSwanExitRegistrarFn` registrar(s) were left a NO-OP, so HOT RELOAD WILL DO NOTHING for " +
            "this module: no @Composable EXIT is reachable and every reloaded call into it is skipped. " +
            "This means the HotSwan runtime is missing from the compile classpath (or is too old to " +
            "declare `HotSwanExitRegistry`) — add/upgrade the HotSwan runtime dependency.",
        )
      } else {
        // The same registrar fill registers this module's top-level CompositionLocal vals and the public
        // val getters of their type-argument classes (theme tokens: colors, typography, …). An older
        // runtime without these registries skips them with a log, never a build failure.
        val localsToRegister: List<IrProperty> = when {
          compositionLocals.isEmpty() -> emptyList()
          compositionLocalRegistryObject == null || compositionLocalRegisterFn == null -> {
            // Only reachable when the runtime is on the classpath but predates this registry: a real
            // version skew. A whole reload category (theme and CompositionLocal edits) stops applying, so
            // this is a warning.
            warn(
              "`HotSwanCompositionLocalRegistry` absent on the classpath (HotSwan runtime older than the " +
                "compiler plugin) — ${compositionLocals.size} compositionLocal registration(s) skipped; " +
                "edits to those CompositionLocals will not hot-reload. Align the HotSwan runtime version.",
            )
            emptyList()
          }
          else -> compositionLocals.toList()
        }
        val gettersToRegister: List<Pair<IrClass, IrProperty>> = when {
          getterRegistryObject == null || getterRegisterFn == null -> {
            if (localsToRegister.isNotEmpty()) {
              warn(
                "`HotSwanGetterRegistry` absent on the classpath (older runtime) — " +
                  "theme-getter registration(s) skipped.",
              )
            }
            emptyList()
          }
          // The getter registry also stores the curated `State.value` getter, so the getter fill does not
          // require this module to declare CompositionLocals. Foreign consumed locals only get the op-10
          // registration: walking a library type-argument class's vals would mint getter ids the producer
          // never emits, so theme-getter derivation stays limited to module-declared locals.
          else -> deriveThemeGetterProps(localsToRegister.filter { it.parent is IrFile }) + stateValueGetterEntries()
        }
        // Curated cross-library fills: the Modifier-factory shortlist (plus the `Modifier` companion
        // accessor) into `HotSwanFunctionRegistry`, and the composable value EXITs (`collectAsState*`) into
        // `HotSwanValueExitRegistry`. Registries and targets resolve from the classpath by FQN; each entry
        // skips with one log, never a build failure.
        val curatedFactories: List<ResolvedFactory>
        val modifierCompanion: IrClassSymbol?
        val autoFactoryEntries: List<ResolvedFactory>
        val omittedSlotEntries: List<OmittedSlotShape>
        val autoSingletonEntries: List<Pair<Int, AutoSingletonVal>>
        val autoObjectEntries: List<Pair<Int, IrClassSymbol>>
        val autoEnumEntryList: List<Pair<Int, AutoEnumEntry>>
        // Baseline-lambda entries (id -> lambda literal). A separate registry (`HotSwanLambdaRegistry`) and
        // id namespace (the `HotSwanLambda|` fingerprint prefix), so these ids cannot collide with the op-13
        // `takenIds`; entries are deduplicated by fingerprint (the collection map's key) and have their own
        // cap.
        val lambdaEntries: List<Pair<Int, IrFunctionExpression>> =
          if (lambdaRegistryObject == null || lambdaRegisterFn == null) {
            if (autoLambdas.isNotEmpty()) {
              warn(
                "`HotSwanLambdaRegistry` absent on the classpath (older runtime) — " +
                  "${autoLambdas.size} baseline-lambda registration(s) skipped.",
              )
            }
            emptyList()
          } else {
            val out = ArrayList<Pair<Int, IrFunctionExpression>>()
            for ((fp, lambda) in autoLambdas) {
              if (out.size >= LAMBDA_REGISTRATION_CAP) {
                warn(
                  "OP_MAKE_LAMBDA baseline-lambda registration hit the per-module cap " +
                    "($LAMBDA_REGISTRATION_CAP) — remaining lambdas skipped (their streams install-reject).",
                )
                break
              }
              out.add(fp.hashCode() to lambda)
            }
            out
          }
        if (functionRegistryObject == null || functionRegisterFn == null) {
          warn(
            "`HotSwanFunctionRegistry` absent on the classpath (older runtime) — " +
              "curated Modifier-factory registration(s) skipped.",
          )
          curatedFactories = emptyList()
          modifierCompanion = null
          autoFactoryEntries = emptyList()
          omittedSlotEntries = emptyList()
          autoSingletonEntries = emptyList()
          autoObjectEntries = emptyList()
          autoEnumEntryList = emptyList()
        } else {
          curatedFactories = resolveCuratedFactories()
          modifierCompanion = resolveModifierCompanion()
          // Assemble the auto op-13 entries: deduplicate against the curated ids, the companion id and each
          // other (curated wins, since its `requiredCount` is authoritative), then apply the registration
          // cap (a truncated id only means a stream rejected at install, never a crash).
          val takenIds = HashSet<Int>()
          curatedFactories.forEach { takenIds.add(it.id) }
          if (modifierCompanion != null) takenIds.add(MODIFIER_COMPANION_ID_STRING.hashCode())
          var autoBudget = AUTO_REGISTRATION_CAP
          fun budgetTake(): Boolean = (autoBudget > 0).also { if (it) autoBudget-- }

          // A file-private entry registers from its own file's function, not this registrar's body, so it
          // does not draw on this budget.
          fun admit(decl: IrDeclaration): Boolean = isFilePrivate(decl) || budgetTake()
          val factoriesOut = ArrayList<ResolvedFactory>()
          for ((idString, fn) in autoFactories) {
            val resolved = resolveAutoFactory(idString, fn) ?: continue
            if (!takenIds.add(resolved.id)) continue
            if (!admit(fn)) continue
            factoriesOut.add(resolved)
          }
          autoFactoryEntries = factoriesOut
          val singletonsOut = ArrayList<Pair<Int, AutoSingletonVal>>()
          for ((idString, entry) in autoSingletonVals) {
            val id = idString.hashCode()
            if (!takenIds.add(id)) continue
            if (!admit(entry.property)) continue
            singletonsOut.add(id to entry)
          }
          autoSingletonEntries = singletonsOut
          val objectsOut = ArrayList<Pair<Int, IrClassSymbol>>()
          for ((idString, sym) in autoObjects) {
            val id = idString.hashCode()
            if (!takenIds.add(id)) continue
            if (!budgetTake()) break
            objectsOut.add(id to sym)
          }
          autoObjectEntries = objectsOut
          val enumsOut = ArrayList<Pair<Int, AutoEnumEntry>>()
          for ((idString, entry) in autoEnumEntries) {
            val id = idString.hashCode()
            if (!takenIds.add(id)) continue
            if (!budgetTake()) break
            enumsOut.add(id to entry)
          }
          autoEnumEntryList = enumsOut
          // Beyond-cap omitted-slot shapes, deduplicated in the same `takenIds` space (they are plain
          // `HotSwanFunctionRegistry` keys). Taken last on purpose: one shape serves one call shape, while
          // every entry above serves every call site of its declaration, so under budget pressure the
          // cheaper coverage must win. Taking them last means they only spend budget that would otherwise go
          // unused.
          val omittedOut = ArrayList<OmittedSlotShape>()
          var omittedDropped = 0
          for ((idString, observed) in observedSuppliedSets) {
            val fn = autoFactories[idString] ?: continue
            for (shape in omittedSlotShapes(idString, fn, observed)) {
              // Check the budget before claiming the id: a claimed but unregistered id would make a later
              // collector skip its own entry for an id nothing registers.
              if (shape.id in takenIds) continue
              // Budget exhausted: later module shapes drop too, but a file-private one draws no budget.
              if (!admit(fn)) {
                omittedDropped++
                continue
              }
              takenIds.add(shape.id)
              omittedOut.add(shape)
            }
          }
          omittedSlotEntries = omittedOut
          // Omitted-slot shapes are taken last, so they are the first the cap drops; count them separately
          // because the generic cap warning does not say which kind lost.
          lastOmittedShapesDropped = omittedDropped
          if (autoBudget == 0) {
            warn(
              "Auto-registration hit the per-module cap ($AUTO_REGISTRATION_CAP) — remaining " +
                "candidates skipped (their streams install-reject; tighten admission if this recurs).",
            )
          }
        }
        // Merge the collected member getters into the same getter-registry fill, deduplicated by contract
        // id string against the theme getters, the curated `State.value` and each other.
        val allGetters: List<Pair<IrClass, IrProperty>>
        if (getterRegistryObject == null || getterRegisterFn == null) {
          allGetters = gettersToRegister
        } else {
          val seen = HashSet<String>()
          gettersToRegister.forEach { (cls, prop) ->
            cls.fqNameWhenAvailable?.asString()?.let { seen.add("$it.${prop.name.asString()}") }
          }
          val merged = ArrayList(gettersToRegister)
          for ((idString, pair) in autoGetters) {
            if (seen.add(idString)) merged.add(pair)
          }
          allGetters = merged
        }
        val valueExits: List<ResolvedCuratedValueExit> =
          if (valueExitRegistryObject == null || valueExitRegisterFn == null) {
            warn(
              "`HotSwanValueExitRegistry` absent on the classpath (older runtime) — " +
                "curated value-EXIT registration(s) skipped.",
            )
            emptyList()
          } else {
            // The resource value-parameter EXITs (`stringResource`/`painterResource`) share this registry
            // with the extension-receiver `collectAsState*` EXITs, both keyed by the receiver-only id. The
            // argument-carrying `animate*AsState(target)` EXITs share it too (keyed by the supplied target
            // type), distinguished only by the invoker shape chosen at registration.
            resolveCuratedValueExits(calledComposables) +
              resolveCuratedValueParamExits(calledComposables) +
              resolveCuratedAnimateAsStateExits(calledComposables) +
              // The Flow-receiver argument-carrying collect exits (`args[0]` = Flow, `args[1]` = initial).
              resolveCuratedFlowArgValueExits(calledComposables) +
              resolveRememberSaveableExit(calledComposables)
          }
        // Auto-collected `@Composable` singleton-getter EXITs share this registry, so they are deduplicated
        // against the curated ids by resolved int id (curated wins, since its argument contract is
        // authoritative) and against each other by id string at collection. Same gate as the curated set.
        val composableGetterExits: List<Pair<Int, AutoComposableGetterExit>> =
          if (valueExitRegistryObject == null || valueExitRegisterFn == null) {
            emptyList()
          } else {
            val takenValueExitIds = HashSet<Int>()
            valueExits.forEach { takenValueExitIds.add(it.id) }
            autoComposableGetterExits.values.mapNotNull { entry ->
              val id = entry.idString.hashCode()
              if (takenValueExitIds.add(id)) id to entry else null
            }
          }
        val composableArgValueExits: List<Pair<Int, AutoComposableGetterExit>> =
          if (valueExitRegistryObject == null || valueExitRegisterFn == null) {
            emptyList()
          } else {
            val taken = HashSet<Int>()
            valueExits.forEach { taken.add(it.id) }
            composableGetterExits.forEach { taken.add(it.first) }
            autoComposableArgValueExits.values.mapNotNull { entry ->
              val id = entry.idString.hashCode()
              if (taken.add(id)) id to entry else null
            }
          }
        // Scoped-content fills (op 18) need the runtime's `registerScopedContent`; on an older runtime they
        // skip with one log, like every other registry.
        val scopedToRegister: List<IrSimpleFunction> =
          if (registerScopedContentFn == null) {
            if (scopedContentThunks.isNotEmpty() || externalScopedContent.isNotEmpty()) {
              warn(
                "`HotSwanExitRegistry.registerScopedContent` absent on the classpath (older runtime) — " +
                  "${scopedContentThunks.size + externalScopedContent.size} scoped-content registration(s) skipped.",
              )
            }
            emptyList()
          } else {
            scopedContentThunks + externalScopedContent
          }
        // Sorted by fqName so the emitted order, and therefore the runtime's first-wins `@SerialName`
        // resolution, is the same on every build. A same-module `@SerialName` clash is also reported here:
        // the runtime reports it at startup, but a build-time line lets the user fix it before shipping.
        val domainTypes = serializableDomainTypes.sortedBy { it.fqNameWhenAvailable?.asString() ?: it.name.asString() }
        reportDomainTypeSerialNameClashes(domainTypes)
        // A file-private factory or `val` is registered from a function generated in its own file (a
        // private is unreachable from the registrar's file), so it leaves the module lists here. Likewise a
        // lambda that references a top-level private of its own file is registered from that file's
        // function, where the reference resolves.
        val lambdaHomes = lambdaEntries.map { ownFileHomeOf(it.second) }
        val ownFileLambdaEntries = lambdaEntries.indices.mapNotNull { i ->
          lambdaHomes[i]?.let { home -> Triple(lambdaEntries[i].first, lambdaEntries[i].second, home) }
        }
        val moduleLambdaEntries = lambdaEntries.filterIndexed { i, _ -> lambdaHomes[i] == null }
        val filePrivateRegistrars = buildFilePrivateRegistrars(
          autoFactoryEntries,
          omittedSlotEntries,
          autoSingletonEntries,
          ownFileLambdaEntries,
          filePrivateExits,
        )
        val moduleFactoryEntries = autoFactoryEntries.filterNot { isFilePrivate(it.fn) }
        val moduleOmittedSlotEntries = omittedSlotEntries.filterNot { isFilePrivate(it.fn) }
        val moduleSingletonEntries = autoSingletonEntries.filterNot { isFilePrivate(it.second.property) }
        val filledFqNames = LinkedHashSet<String>()
        for (target in registrars) {
          // The leaf list includes the omittable-content thunks (same funKey in both maps, see above) and
          // this module's eligible external called EXITs (registrar only; the bridge stays module-local).
          val n = fillRegistrar(
            target, leafDispatchThunks + externalLeafExits, contentThunks + externalContent,
            scopedToRegister,
            localsToRegister, allGetters,
            curatedFactories, modifierCompanion, valueExits,
            metroSpecs = if (valueExitRegistryObject != null && valueExitRegisterFn != null) {
              metroSpecs.values
            } else {
              emptyList() // older runtime: skipped like every curated value-EXIT fill
            },
            moduleFactoryEntries, moduleOmittedSlotEntries,
            moduleSingletonEntries, autoObjectEntries, autoEnumEntryList,
            moduleLambdaEntries, composableGetterExits + composableArgValueExits,
            promotedSaverEnums.toList(),
            // Op 37, pre-gated on the runtime function resolving (older runtime: skipped, streams rejected).
            if (registerMultiContentFn != null) multiContentThunks + externalMultiContent else emptyList(),
            // Op 40, same pre-gate.
            if (registerScoped2ContentFn != null) scoped2ContentThunks + externalScoped2Content else emptyList(),
            autoCtors.toList(),
            domainTypes,
            autoTypeTests.toList(),
            filePrivateRegistrars,
          )
          claimed.add(target)
          val fqName = target.fqNameWhenAvailable?.asString()
          if (fqName != null) filledFqNames.add(fqName)
          // Baseline lambdas the hoist gates rejected: a body not closed over its own tree
          // ([rebuiltBodyIsClosed]: a residual capture, or a non-local `return@outerLambda` naming a
          // function the copy does not contain), a local class declaration, or a file-local reference that
          // would not link from the registrar's file ([rebuiltBodyIsLinkable]). The `UNCLOSED` bucket covers
          // both closure escapes, so its wording names both.
          val droppedLambdaNote = if (lastFillDroppedLambdas > 0) {
            " ($lastFillDroppedLambdas dropped — not hoistable into the registrar's file: " +
              "$lastFillDroppedUnclosed with a residual capture or a non-local return, " +
              "$lastFillDroppedLocalClass declaring a local/anonymous class (its klib signature is anchored " +
              "to the original enclosing declaration), " +
              "$lastFillDroppedFileLocalRef referencing a file-local declaration)"
          } else {
            ""
          }
          info(
            "generated EXIT registrar `$fqName` — $n registration(s): " +
              "${leafDispatchThunks.size + contentThunks.size + scopedContentThunks.size} composable EXIT(s)" +
              (if (ownFileExits > 0) " (+$ownFileExits file-private, from their own file)" else "") + ", " +
              "${externalLeafExits.size + externalContent.size + externalScopedContent.size} external called EXIT(s) " +
              "(incl. ${scopedContentThunks.size + externalScopedContent.size} scoped-content), " +
              "${localsToRegister.size} compositionLocal(s), ${allGetters.size} getter(s), " +
              "${curatedFactories.size + (if (modifierCompanion != null) 1 else 0)} curated factory(ies), " +
              "${valueExits.size} value EXIT(s), " +
              // Reported separately because it is the only build-time evidence that the cross-module theme
              // accessors the producer emits op 14 for are registered. Zero on a module whose composables
              // read a cross-module theme means every such stream would be rejected at install.
              "${composableGetterExits.size} composable getter EXIT(s), " +
              "${composableArgValueExits.size} arg-carrying value EXIT(s), " +
              "${autoFactoryEntries.size} auto factory(ies), " +
              // Reported separately because it is the only build-time evidence that the beyond-cap
              // `.copy(namedArg = …)` streams the producer emits are registered. Zero on a module whose
              // composables call one means every such stream would be rejected at install.
              "${omittedSlotEntries.size} omitted-slot shape(s)" +
              (if (lastOmittedShapesDropped > 0) " (+ dropped at the cap)" else "") + ", " +
              // Zero on a module whose route/state types the save ladder can carry means every warm
              // restart there falls back to `init()`; this is the only build-time signal for that.
              "${domainTypes.size} domain type(s), " +
              "${autoSingletonEntries.size + autoObjectEntries.size + autoEnumEntryList.size} auto singleton(s), " +
              "${moduleLambdaEntries.size - lastFillDroppedLambdas + ownFileHoistedLambdas} baseline lambda(s)" +
              droppedLambdaNote +
              (
                if (ownFileLambdaEntries.isNotEmpty()) {
                  " ($ownFileHoistedLambdas hoisted into their own file for its privates" +
                    (if (ownFileDroppedLambdas > 0) ", $ownFileDroppedLambdas dropped there" else "") + ")"
                } else {
                  ""
                }
                ) +
              (
                if (displacedLambdaWrappers > 0) {
                  " ($displacedLambdaWrappers Compose-memoization wrapper(s) displaced by the real lambda)"
                } else {
                  ""
                }
                ) +
              // The op-19 adapter-shell de-erasure, reported because it is otherwise unobservable: it
              // changes the id a capturing lambda is filed under, never how many register, so the counts
              // above cannot tell a working de-erasure from a dead one. Zero on a module whose composables
              // capture enclosing parameters means the shell shape stopped matching (Compose or
              // `ReloadableAdapterInjector` changed) and capturing lambdas are being rejected again.
              " ($deErasedCaptureSlots adapter-shell capture slot(s) de-erased to their source param)",
          )
        }
        claimed.addAll(eligible) // claimed so the reload prologue leaves these EXIT targets untouched
        // Record the filled registrar fqNames in the module manifest a startup aggregator reads to call
        // every module's registrar before `setContent`. The eligible thunks are passed too: a
        // FIR-synthesized registrar has a synthetic source path, so the manifest anchors off a real
        // EXIT-target source file instead, which matters on Kotlin/Native where there is no
        // [outputDirectory] fallback. The per-file functions serve as anchors as well, for a module whose
        // composables are all file-private.
        writeRegistrarManifest(registrars, eligible + filePrivateRegistrars, filledFqNames, domainTypes)
      }
    }
    return claimed
  }

  private fun isBridge(fn: IrSimpleFunction, simpleName: String): Boolean =
    fn.name.asString() == simpleName &&
      (fn.parent as? IrClass)?.fqNameWhenAvailable?.asString() == HOTSWAN_COMPOSABLE_THUNKS_FQN

  /**
   * A hand-declared `@HotSwanExitRegistrarFn` registrar whose no-op body this pass fills. Matched by the
   * marker annotation, so every plugin-applied module fills its own registrar with its own thunks (the
   * compiler cannot rewrite a dependency's registrar body).
   */
  private fun isRegistrar(fn: IrSimpleFunction): Boolean =
    fn.annotationsCompat.any { it.type.classFqName?.asString() == HOTSWAN_EXIT_REGISTRAR_FN_FQN }

  /**
   * No receiver except at most one extension receiver (`ColumnScope.AnimatedVisibility`): the stream pushes
   * it first, so the invoker reads it from `args[0]` ([buildComposableCall]). A dispatch or context
   * receiver has no such slot.
   */
  private fun hasOnlyExtensionReceiver(fn: IrSimpleFunction): Boolean =
    fn.parameters.all { it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.ExtensionReceiver } &&
      fn.parameters.count { it.kind == IrParameterKind.ExtensionReceiver } <= 1

  /**
   * Whether an EXIT candidate is dispatchable: a lowered, `DEFINED`, public or internal, non-inline,
   * Unit-returning `@Composable` with at most an extension receiver, callable as
   * `Foo(args[i] as T…, c, 0)`. Targets with `$default` parameters are eligible: with the
   * [defaultOmittedObject] sentinel the invoker computes the mask at runtime (see [buildComposableCall]),
   * otherwise it passes every argument with mask 0. An unrecognized synthetic parameter bails, since its
   * slot cannot be derived. Skips warn only for hand-marked thunks ([warnOnSkip]).
   */
  private fun isEligibleThunk(fn: IrSimpleFunction, warnOnSkip: Boolean = true, allowFilePrivate: Boolean = false): Boolean {
    fun skip(reason: String): Boolean {
      if (warnOnSkip) warn(reason)
      return false
    }
    val fqName = fn.fqNameWhenAvailable?.asString() ?: return false
    if (fn.origin != IrDeclarationOrigin.DEFINED) return false // synthetic/generated fns are never EXIT targets
    if (fn.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) {
      return skip("`$fqName` is not Compose-lowered (no \$composer) — skipped as an EXIT thunk.")
    }
    if (!hasOnlyExtensionReceiver(fn)) {
      return skip("`$fqName` has a dispatch or context receiver — only top-level @Composable EXIT thunks are supported, skipped.")
    }
    // A private or protected @Composable is never an EXIT target: the generated registrar (another class)
    // cannot legally call it, and even where a Kotlin/Native klib serializes the private symbol, the app's
    // final link replaces the generated invoker body with a partial-linkage stub ("No function found for
    // symbol …Impl"), so the caller's stream is rejected at install. The producer inline-expands a
    // same-module private callee instead (`OP_INVOKE_INLINE_COMPOSABLE`). The exception is
    // [allowFilePrivate]: a file-private callee that cannot be inlined is registered from its own file
    // ([buildFilePrivateRegistrars]), never from the registrar.
    if (fn.visibility != DescriptorVisibilities.PUBLIC && fn.visibility != DescriptorVisibilities.INTERNAL &&
      !(allowFilePrivate && isFilePrivate(fn))
    ) {
      return skip("`$fqName` is not public/internal — the generated registrar could not legally call it, skipped as an EXIT thunk.")
    }
    if (fn.isInline) {
      return skip("`$fqName` is an inline @Composable — skipped as an EXIT thunk (a synthesized non-inlined call site is not known to be safe).")
    }
    if (fn.parameters.any { p ->
        p.name.asString().startsWith("$") &&
          p.type.classFqName?.asString() != COMPOSER_FQN_STRING &&
          !p.name.asString().startsWith(PARAM_CHANGED) &&
          !p.name.asString().startsWith(PARAM_DEFAULT)
      }
    ) {
      return skip("`$fqName` has an unrecognized synthetic parameter — skipped as an EXIT thunk.")
    }
    if (fn.returnType != pluginContext.irBuiltIns.unitType) {
      return skip("`$fqName` is not Unit-returning — only Unit @Composable EXIT thunks are supported, skipped.")
    }
    // A generic callee is dispatchable (its type arguments are erased to their bounds at build time, see
    // [buildComposableCall]) unless the erasure would be unsound.
    if (!typeParamsErasable(fn)) {
      return skip("`$fqName` has a type parameter this pass cannot erase (reified, an intersection/self-referential bound, or a bare-`T` value param) — skipped as an EXIT thunk.")
    }
    // The stored invoker carries one content slot: either plain `(Composer, Int) -> Unit`
    // (`HotSwanExitContentInvoker`) or, for op 18, scoped `Function3<ScopeT, Composer, Int, Unit>`
    // (`HotSwanExitScopedContentInvoker`, covering `BoxScope.() -> Unit` and single-argument `(T) -> Unit`).
    // Anything that cannot be threaded from those slots would fail with a ClassCastException at runtime,
    // so it is skipped; multi-content and arity-2 scoped content are handled below.
    val contentParams = fn.parameters.filter { isContentLambdaParam(it) }
    if (contentParams.size > 1) {
      // A multi-content callee (op 37) is dispatchable if every slot is plain or scoped: the interpreter
      // builds the matching lambda per the stream's shape flag, and the invoker casts `contents[k]` to each
      // slot's own lowered FunctionN (the op-18 contravariance contract). An arity-2+ slot cannot be
      // threaded. A defaulted slot also needs the sentinel runtime (the producer emits -1 for an omitted
      // one, masked through `$default`).
      if (contentParams.all { isPlainContentShape(it) || isScopedContentShape(it) } &&
        (contentParams.none { isDefaultedSourceParam(it) } || (defaultOmittedObject != null && intOrFn != null))
      ) {
        return true
      }
      return skip("`$fqName` has ${contentParams.size} @Composable-lambda parameters and is outside the multi-content shape (an arity-2+ slot, or a defaulted slot without the sentinel runtime) — skipped as an EXIT thunk.")
    }
    if (contentParams.size == 1 &&
      !isPlainContentShape(contentParams[0]) &&
      !isScopedContentShape(contentParams[0]) &&
      !isScoped2ContentShape(contentParams[0]) // the AnimatedContent arity-2 shape
    ) {
      return skip("`$fqName`'s content lambda has 3+ parameters — skipped as an EXIT thunk.")
    }
    return true
  }

  /**
   * External-callee admission: [isEligibleThunk]'s shape bar for a classpath symbol, which cannot pass the
   * `DEFINED` check, with stricter clauses: public only (a dependency's `internal` is not callable from
   * here); erasable type parameters ([typeParamsErasable]); lowered (`$composer` present, which also skips
   * a JVM-jar `@Composable` in its unlowered metadata shape); and for a target with `$default` parameters,
   * the sentinel runtime, without which an omitted argument's sentinel would reach `args[i] as T` and fail
   * at render. Skips are quiet.
   */
  private fun isEligibleExternalExit(fn: IrSimpleFunction): Boolean {
    if (exitTargetFqName(fn) == null) return false
    if (fn.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return false
    if (!hasOnlyExtensionReceiver(fn)) return false
    if (fn.visibility != DescriptorVisibilities.PUBLIC) return false
    val contentParams = fn.parameters.filter { isContentLambdaParam(it) }
    // Inline is admitted only for a content-taking callee (`inline fun Box/Column/Row`). The generated
    // registrar call is ordinary IR emitted before the backend's function inlining, so it is inlined
    // exactly like a source call: the content value binds to a temporary and `content(...)` becomes
    // `tmp.invoke(scope, composer, …)`. An inline leaf external stays excluded.
    if (fn.isInline && contentParams.isEmpty()) return false
    if (!typeParamsErasable(fn)) return false // see [typeParamsErasable] / [buildComposableCall]
    if (fn.parameters.any { p ->
        p.name.asString().startsWith("$") &&
          p.type.classFqName?.asString() != COMPOSER_FQN_STRING &&
          !p.name.asString().startsWith(PARAM_CHANGED) &&
          !p.name.asString().startsWith(PARAM_DEFAULT)
      }
    ) {
      return false
    }
    if (fn.returnType != pluginContext.irBuiltIns.unitType) return false
    if (fn.parameters.any { it.name.asString().startsWith(PARAM_DEFAULT) } &&
      (defaultOmittedObject == null || intOrFn == null)
    ) {
      return false
    }
    if (contentParams.size > 1) { // op 37: same bar as the module-local multi-content admission
      return contentParams.all { isPlainContentShape(it) || isScopedContentShape(it) } &&
        (contentParams.none { isDefaultedSourceParam(it) } || (defaultOmittedObject != null && intOrFn != null))
    }
    if (contentParams.size == 1 &&
      !isPlainContentShape(contentParams[0]) &&
      !isScopedContentShape(contentParams[0]) &&
      !isScoped2ContentShape(contentParams[0])
    ) {
      return false
    }
    return true
  }

  /**
   * The funKey fqName of an EXIT target, climbing past a file-facade class parent like
   * [registeredContractIdString]: a classpath-deserialized top-level function (JVM) is parented to `…Kt`,
   * whose name must not leak into the key (the producer hashes the source fqName `pkg.Fn`). For a
   * module-local top-level function (parented to its [org.jetbrains.kotlin.ir.declarations.IrFile]) or a
   * Kotlin/Native klib one the climb is a no-op.
   */
  private fun exitTargetFqName(fn: IrSimpleFunction): String? {
    var parent = fn.parent
    if (parent is IrClass) parent = parent.parent // climb past a file-facade class (classpath-deserialized)
    val pkg = (parent as? IrPackageFragment)?.packageFqName?.asString()
      ?: return fn.fqNameWhenAvailable?.asString()
    return if (pkg.isEmpty()) fn.name.asString() else "$pkg.${fn.name.asString()}"
  }

  /**
   * `true` if [p] is the lowered `@Composable () -> Unit` shape, `kotlin.Function2<Composer, Int, Unit>`,
   * the only content shape `HotSwanExitContentInvoker` can thread. Scoped or parameterized content
   * (`RowScope.() -> Unit`, `(Item) -> Unit`) lowers to `Function3<…, Composer, Int, Unit>` and fails this.
   */
  private fun isPlainContentShape(p: IrValueParameter): Boolean {
    if (p.type.classFqName?.asString() != "kotlin.Function2") return false
    val simple = p.type as? IrSimpleType ?: return false
    return (simple.arguments.getOrNull(0) as? IrTypeProjection)?.type
      ?.classFqName?.asString() == COMPOSER_FQN_STRING
  }

  /**
   * `true` if [p] is the lowered scoped or single-argument content shape (op 18):
   * `kotlin.Function3<ScopeT, Composer, Int, Unit>`, which both `@Composable ScopeT.() -> Unit` and
   * `@Composable (T) -> Unit` become; after lowering the two are indistinguishable and are threaded the
   * same way. The runtime's `(Any?, Composer, Int) -> Unit` content lambda is a subtype of every such
   * `Function3` by parameter contravariance, so the invoker passes it without adaptation and the callee
   * invokes it with the live scope or item, which becomes the nested stream's `params[0]`. `Composer` at
   * index 1 is the discriminator; `ScopeT.(A) -> Unit` (`Function4`) is [isScoped2ContentShape]'s.
   */
  private fun isScopedContentShape(p: IrValueParameter): Boolean {
    if (p.type.classFqName?.asString() != "kotlin.Function3") return false
    val simple = p.type as? IrSimpleType ?: return false
    return (simple.arguments.getOrNull(1) as? IrTypeProjection)?.type
      ?.classFqName?.asString() == COMPOSER_FQN_STRING
  }

  /** The arity-2 scoped shape `Function4<Scope, S, Composer, Int, Unit>` (`AnimatedContent`). */
  private fun isScoped2ContentShape(p: IrValueParameter): Boolean {
    if (p.type.classFqName?.asString() != "kotlin.Function4") return false
    val simple = p.type as? IrSimpleType ?: return false
    return (simple.arguments.getOrNull(2) as? IrTypeProjection)?.type
      ?.classFqName?.asString() == COMPOSER_FQN_STRING
  }

  /** The single content-lambda param of an eligible content/scoped thunk (exactly one by eligibility). */
  private fun contentParamOf(fn: IrSimpleFunction): IrValueParameter =
    fn.parameters.first { isContentLambdaParam(it) }

  /**
   * Replaces [target]'s no-op body with `if (id == key_i) Thunk_i(args[j] as T…, [content,] c, 0)` per
   * [eligible] thunk. [contentParam] is the bridge's content-lambda parameter when filling
   * `invokeComposableWithContent`, or null for the leaf `invokeComposable`.
   */
  private fun fillDispatch(
    target: IrSimpleFunction,
    eligible: List<IrSimpleFunction>,
    contentParam: IrValueParameter?,
  ) {
    val idParam = target.parameters.first { it.name.asString() == PARAM_ID }
    val argsParam = target.parameters.first { it.name.asString() == PARAM_ARGS }
    val composerParam = target.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }

    target.body = DeclarationIrBuilder(pluginContext, target.symbol).irBlockBody {
      for (thunk in eligible) {
        val key = composableFunKey(thunk.fqNameWhenAvailable!!.asString(), thunk)
        // Distinct ids ⇒ at most one branch fires; no `return` needed (evaluating the other `if`s is a no-op).
        +irIfThen(
          pluginContext.irBuiltIns.unitType,
          irEquals(irGet(idParam), irInt(key)),
          buildComposableCall(thunk, argsParam, composerParam, contentParam),
        )
      }
    }
  }

  /**
   * Builds the lowered call `Thunk(args[0] as T0, …, [content,] c, $changed)`: value arguments come from
   * `args` cast to their declared types, a content parameter is threaded straight from [contentParam] (the
   * interpreter built it in the lowered shape), and `$composer` comes from [composerParam].
   *
   * `$changed`: a value slot stays 0 ("unknown"), as a compiled caller passes for a non-static argument,
   * so Compose compares it against the stored value itself. A content slot carries `ParamState.Different`
   * (`0b010`). A compiled caller memoizes a `@Composable` lambda argument and passes non-zero bits, so the
   * callee never calls `changedInstance(content)`; with 0, that call writes one extra slot into the
   * callee's group before its own `remember`, and the first compiled-to-interpreted reload of the call site
   * would re-initialize that `remember`, a state loss the sibling-shape gate cannot see. `Different` is
   * exactly what `changedInstance` would compute for the interpreter's fresh lambda. Not `Static` (`0b011`),
   * which would let the callee skip and re-enter through a `ComposableLambdaImpl` restart scope the raw
   * lambda does not have.
   *
   * `$default`: when the [defaultOmittedObject] sentinel is available and [thunk] has a `$default` word,
   * each defaulted source parameter becomes
   * ```
   * if (args[i] === HotSwanDefaultOmitted) <dead placeholder> else args[i] as T
   * ```
   * and its bit (31 per word, by source position, as in Compose's `IrDefaultBitMaskValue`) is OR-ed in
   * under the same condition. The placeholder is never read (the callee's prologue overwrites it) and
   * matches what Compose passes for an omitted argument (`ComposerParamTransformer.defaultArgumentFor`; see
   * [deadPlaceholder]). Otherwise `$default` is 0 and every argument is required.
   */
  private fun IrBuilderWithScope.buildComposableCall(
    thunk: IrSimpleFunction,
    argsParam: IrValueParameter,
    composerParam: IrValueParameter,
    contentParam: IrValueParameter?,
    contentsParam: IrValueParameter? = null, // op 37: `contents[i]` threads the i-th plain content slot
  ): IrExpression {
    val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, thunk.symbol)
    // Erase the callee's type arguments: `fromSymbolOwner` leaves every slot null, so a generic thunk
    // would otherwise get unbound type arguments. The substitution below also rewrites slot types, so
    // `factory: () -> T` is cast to `() -> UIView` instead of leaving a free `T` in the registrar's file,
    // which Kotlin/Native partial linkage turns into a throwing invoker (see
    // `GenericErasureRegistrationTest`). [typeParamsErasable], checked by both callers, guarantees the map
    // exists. The type-argument loop is not observable on current toolchains, but malformed IR the backend
    // happens to accept is not a contract.
    val erasure = typeParamErasure(thunk).orEmpty()
    for ((t, tp) in thunk.typeParameters.withIndex()) {
      call.typeArguments[t] = erasure[tp.symbol] ?: pluginContext.irBuiltIns.anyNType
    }
    val substitutor = if (erasure.isEmpty()) {
      null
    } else {
      IrTypeSubstitutor(erasure.mapValues { (_, t) -> makeTypeProjection(t, Variance.INVARIANT) })
    }

    /** The slot's type after erasure, which the generated cast or placeholder must target. */
    fun slotType(t: IrType): IrType =
      if (substitutor == null) t else substituteTotally(t, erasure.keys, substitutor)
    val maskCapable = defaultOmittedObject != null && intOrFn != null &&
      thunk.parameters.any { it.name.asString().startsWith(PARAM_DEFAULT) }
    // Pass 1: classify every parameter slot. `srcIdx` counts source value parameters (including a threaded
    // content parameter, which still has a `$default` bit position); `argIdx` counts only slots pulled
    // from `args` (the interpreter's packed order, which excludes threaded content). Sentinel-conditional
    // contributions are collected here and folded into the `$default` words in pass 2, which keeps the
    // emission independent of parameter order.
    val exprs = arrayOfNulls<IrExpression>(thunk.parameters.size)
    val defaultWordSlots = ArrayList<Int>() // param indices of the `$default`/`$default1`/… words, in order
    val changedWordSlots = ArrayList<Int>() // param indices of the `$changed`/`$changed1`/… words, in order
    // Source positions of the threaded @Composable-lambda parameters, which carry `ParamState.Different`
    // in the `$changed` words (see the KDoc); every other slot stays 0.
    val contentSrcSlots = ArrayList<Int>()
    // (srcIdx, array, index) of each sentinel-maskable defaulted slot. The array is `args` for a value slot
    // and `contents` (op 37) for a content slot; pass 2 re-checks the sentinel against the same array.
    val maskBits = ArrayList<Triple<Int, IrValueParameter, Int>>()
    var argIdx = 0
    var srcIdx = 0
    var contentSlotIdx = 0 // op 37: which content slot the next content parameter pulls
    // Compose gives an extension receiver the first `$changed` slot and no `$default` bit, so the value params keep
    // their source indices for `$default` and sit one `$changed` slot later (pinned against Compose's own call).
    val changedSlotOffset = thunk.parameters.count { it.kind == IrParameterKind.ExtensionReceiver }
    for ((i, p) in thunk.parameters.withIndex()) {
      when {
        // The extension receiver rides `args[0]`: the stream pushes it before the value args.
        p.kind == IrParameterKind.ExtensionReceiver -> exprs[i] = irAs(arrayGet(argsParam, argIdx++), slotType(p.type))
        p.type.classFqName?.asString() == COMPOSER_FQN_STRING -> exprs[i] = irGet(composerParam)
        // `$changed` words (and `$changed1` above 10 parameters), filled in pass 2: 0 for value slots
        // (Compose slot-compares itself), `ParamState.Different` for a threaded content slot.
        p.name.asString().startsWith(PARAM_CHANGED) -> changedWordSlots.add(i)
        // `$default` words, filled in pass 2 from the sentinel contributions; 0 when there are none, so
        // the callee's default-initialization branches do not fire.
        p.name.asString().startsWith(PARAM_DEFAULT) -> defaultWordSlots.add(i)
        // The content lambda has the same lowered `Function2<Composer,Int,Unit>` type on both sides, so it
        // is threaded directly, like `$composer`. Only reachable through the content bridge; supplied
        // content is never masked, but it still occupies a source position.
        contentParam != null && isContentLambdaParam(p) -> {
          exprs[i] = irGet(contentParam)
          contentSrcSlots += srcIdx++
        }
        // Op 37: the k-th content slot reads `contents[k]` (typed `Array<Any?>` so the sentinel fits). A
        // defaulted slot gets the sentinel conditional, masked through `$default` like a value slot (the
        // producer emits -1 and the runtime passes the sentinel); a required slot is cast.
        contentsParam != null && isContentLambdaParam(p) -> {
          val k = contentSlotIdx++
          val s = srcIdx++
          contentSrcSlots += s
          val ct = slotType(p.type)
          exprs[i] = if (maskCapable && isDefaultedSourceParam(p)) {
            maskBits += Triple(s, contentsParam, k)
            irIfThenElse(
              ct,
              irSentinelCheck(contentsParam, k),
              deadPlaceholder(ct),
              irAs(arrayGet(contentsParam, k), ct),
            )
          } else {
            irAs(arrayGet(contentsParam, k), ct)
          }
        }
        else -> {
          val a = argIdx++
          val s = srcIdx++
          val slot = slotType(p.type) // erased; identical to `p.type` for a non-generic callee
          exprs[i] = if (maskCapable && isDefaultedSourceParam(p)) {
            maskBits += Triple(s, argsParam, a)
            irIfThenElse(
              slot,
              irSentinelCheck(argsParam, a),
              deadPlaceholder(slot),
              irAs(arrayGet(argsParam, a), slot),
            )
          } else {
            irAs(arrayGet(argsParam, a), slot) // source value param <- (args[i] as T)
          }
        }
      }
    }
    // Pass 2a: each `$changed` word gets `ParamState.Different` at every threaded content slot it covers
    // and 0 elsewhere. Compose packs 10 slots per word, 3 bits each, starting at bit 1 (bit 0 is the
    // force-execute bit and stays clear); a word covering no content slot is the literal 0, which is the
    // case for every value-only callee.
    for ((w, slot) in changedWordSlots.withIndex()) {
      var bits = 0
      for (src in contentSrcSlots) {
        val s = src + changedSlotOffset
        if (s / CHANGED_SLOTS_PER_WORD == w) {
          bits = bits or (PARAM_STATE_DIFFERENT shl ((s % CHANGED_SLOTS_PER_WORD) * CHANGED_BITS_PER_SLOT + 1))
        }
      }
      exprs[slot] = irInt(bits)
    }
    // Pass 2b: each `$default` word is the OR-chain of its parameters' sentinel bits (31 bits per word); a
    // word with no maskable parameter stays the literal 0.
    for ((w, slot) in defaultWordSlots.withIndex()) {
      val contribs = maskBits.filter { (s, _, _) -> s / DEFAULT_BITS_PER_WORD == w }.map { (s, arr, a) ->
        irIfThenElse(
          pluginContext.irBuiltIns.intType,
          irSentinelCheck(arr, a),
          irInt(1 shl (s % DEFAULT_BITS_PER_WORD)),
          irInt(0),
        ) as IrExpression
      }
      exprs[slot] = if (contribs.isEmpty()) {
        irInt(0)
      } else {
        contribs.reduce { acc, e -> irCallOp(intOrFn!!, pluginContext.irBuiltIns.intType, acc, e) }
      }
    }
    for ((i, e) in exprs.withIndex()) call.arguments[i] = e
    return call
  }

  /**
   * The sound erasure of one of a callee's own type parameters. An op-stream carries no type arguments, so
   * a synthesized call to a generic callee picks its own, fixed at build time against the real declaration.
   *
   * `Any?` only works for an unbounded parameter; for `UIKitView<T : UIView>` it violates the bound. The
   * bound itself (`T := UIView`) satisfies the declaration and is the least specific type that does.
   *
   * Null means there is no single sound erasure and the whole callee must be refused: an intersection
   * bound (`<T> where T : A, T : B`), or a self-referential or dependent bound (`T : Comparable<T>`), which
   * would leave the callee's own type parameter dangling in the registrar's file (see
   * [rebuiltBodyIsLinkable]'s `checkType`).
   */
  private fun erasedBound(tp: IrTypeParameter): IrType? {
    // `Any?` is the implicit default upper bound and carries no information; dropping it makes an
    // unbounded `<T>` erase to `Any?`.
    val declared = tp.superTypes.filter { !it.isNullableAny() }
    val bound = when (declared.size) {
      0 -> return pluginContext.irBuiltIns.anyNType
      1 -> declared[0]
      else -> return null // intersection bound
    }
    return if (mentionsTypeParameter(bound)) null else bound
  }

  /** `true` if [type] references a type parameter anywhere (head classifier or any nested argument). */
  private fun mentionsTypeParameter(type: IrType): Boolean {
    if (type.classifierOrNull is IrTypeParameterSymbol) return true
    val simple = type as? IrSimpleType ?: return false
    return simple.arguments.any { a ->
      (a as? IrTypeProjection)?.type?.let { mentionsTypeParameter(it) } == true
    }
  }

  /** Every type-parameter symbol [type] mentions, at any depth, accumulated into [out]. */
  private fun collectTypeParameters(type: IrType, out: MutableSet<IrTypeParameterSymbol>) {
    (type.classifierOrNull as? IrTypeParameterSymbol)?.let { out += it }
    (type as? IrSimpleType)?.arguments?.forEach { a ->
      (a as? IrTypeProjection)?.type?.let { collectTypeParameters(it, out) }
    }
  }

  /**
   * Substitutes [type] only when every type parameter it mentions is in [owned]. A member of a generic
   * class has a receiver typed `Owner<E>` with the class's `E`, which `isAutoRegisterableFactory` admits;
   * `IrTypeSubstitutor` throws on an unsubstituted parameter and would kill the user's compile, so a
   * partial substitution leaves the type untouched instead.
   */
  private fun substituteTotally(
    type: IrType,
    owned: Set<IrTypeParameterSymbol>,
    substitutor: IrTypeSubstitutor,
  ): IrType {
    if (owned.isEmpty()) return type
    val mentioned = HashSet<IrTypeParameterSymbol>()
    collectTypeParameters(type, mentioned)
    if (mentioned.isEmpty()) return type
    return if (owned.containsAll(mentioned)) substitutor.substitute(type) else type
  }

  /**
   * [fn]'s type parameters mapped to their [erasedBound]s; empty for a non-generic callee, null when [fn]
   * cannot be erased soundly. Reified parameters are always refused: erasing `T` would turn the callee's
   * `is T` into a check that is always true.
   */
  private fun typeParamErasure(fn: IrSimpleFunction): Map<IrTypeParameterSymbol, IrType>? {
    if (fn.typeParameters.isEmpty()) return emptyMap()
    val map = HashMap<IrTypeParameterSymbol, IrType>(fn.typeParameters.size)
    for (tp in fn.typeParameters) {
      if (tp.isReified) return null
      map[tp.symbol] = erasedBound(tp) ?: return null
    }
    return map
  }

  /**
   * The admission half of [typeParamErasure]: may this pass generate a call to [fn]? Mirrored in
   * `OpStreamProducer.calleeTypeParamsErasable`; the two must agree, or a stream the producer covers is
   * rejected at install.
   */
  private fun typeParamsErasable(fn: IrSimpleFunction): Boolean {
    if (fn.typeParameters.isEmpty()) return true
    if (typeParamErasure(fn) == null) return false
    // A bare type-parameter value parameter (`AnimatedContent(targetState: S)`) is erasable: the invoker
    // casts to the erasure map's bound and the funKey token is `"?"`. Reified, intersection and
    // self-referential bounds were already refused by [typeParamErasure].
    return true
  }

  /**
   * Assigns [fn]'s erased type arguments onto [call] and returns the matching slot-type mapper, so type
   * arguments and argument casts cannot disagree. Used by the op-13/op-14 invokers, whose admission does
   * not pre-check erasability, so a parameter without a sound bound falls back to `Any?`. The mapper only
   * substitutes totally ([substituteTotally]), since these admissions accept members of generic classes.
   */
  private fun eraseTypeArguments(
    call: IrMemberAccessExpression<*>,
    fn: IrSimpleFunction,
  ): (IrType) -> IrType {
    val anyNType = pluginContext.irBuiltIns.anyNType
    // A member of a generic class (`Set.contains(element: T)`, where `T` is the class's parameter) must
    // erase those too, or the generated cast target leaves a free `T` in the registrar's file, which
    // Kotlin/Native partial linkage turns into a throwing invoker. Call-site type arguments carry only the
    // function's parameters; class parameters are erased in the substitution only.
    val classTps = (fn.parent as? IrClass)?.typeParameters.orEmpty()
    if (fn.typeParameters.isEmpty() && classTps.isEmpty()) return { it }
    val map = HashMap<IrTypeParameterSymbol, IrType>(fn.typeParameters.size + classTps.size)
    for (tp in fn.typeParameters) map[tp.symbol] = (if (tp.isReified) null else erasedBound(tp)) ?: anyNType
    for (tp in classTps) map[tp.symbol] = (if (tp.isReified) null else erasedBound(tp)) ?: anyNType
    for ((t, tp) in fn.typeParameters.withIndex()) call.typeArguments[t] = map[tp.symbol]
    val substitutor = IrTypeSubstitutor(map.mapValues { (_, t) -> makeTypeProjection(t, Variance.INVARIANT) })
    return { t -> substituteTotally(t, map.keys, substitutor) }
  }

  /** `args[index] === HotSwanDefaultOmitted` (referential identity on the runtime sentinel `object`). */
  private fun IrBuilderWithScope.irSentinelCheck(argsParam: IrValueParameter, index: Int): IrExpression =
    irEqeqeq(arrayGet(argsParam, index), irGetObject(defaultOmittedObject!!))

  /**
   * A dead placeholder for a masked (omitted) parameter slot, typed as [type] without running user code.
   * Mirrors the Compose compiler's own omitted-argument stub (`ComposerParamTransformer.defaultValue`, the
   * non-JVM branch): a non-null value class constructs `VC(<placeholder of underlying>)` through its
   * primary constructor (recursively, e.g. `Color(ULong(0L))`); everything else uses
   * `IrConstImpl.defaultValueForType` (zero or false for a primitive, a typed null for a reference). The
   * value is never read: the callee's `$default` prologue overwrites the slot first.
   */
  private fun deadPlaceholder(type: IrType): IrExpression {
    val cls = type.classOrNull?.owner
    if (type is IrSimpleType && !type.isMarkedNullable() && cls != null && cls.isValue) {
      val ctor = cls.primaryConstructor
      // Not `getInlineClassUnderlyingType`: Kotlin 2.4.20 gave it a second parameter, so no single call links on both
      // the 2.3 floor and 2.4.2x. `valueClassRepresentation` has the same descriptor on every supported compiler; a
      // lazy class can still throw computing it, which falls back to the default value as before.
      val representation = runCatching { cls.valueClassRepresentation }.getOrNull()
      val underlying = if (representation is InlineClassRepresentation) representation.underlyingType else null
      if (ctor != null && underlying != null) {
        val construct = IrConstructorCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, type, ctor.symbol)
        val valueSlot = ctor.parameters.indexOfFirst { it.kind == IrParameterKind.Regular }
        if (valueSlot >= 0) {
          construct.arguments[valueSlot] = deadPlaceholder(underlying)
          return construct
        }
      }
    }
    return IrConstImpl.defaultValueForType(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, type)
  }

  /**
   * Replaces [registrar]'s no-op body with the module's registrations: `HotSwanExitRegistry.register(<key>,
   * <lambda>)` per leaf thunk and `registerContent(<key>, <lambda>)` per content thunk (plus the scoped,
   * multi-content and arity-2 variants), followed by the composition-local, getter, function, value-EXIT,
   * lambda and domain-type registrations. Each EXIT `<lambda>` wraps the same lowered call
   * [buildComposableCall] emits for the bridge. Each fill is independent, so an older runtime with only
   * `register` still gets its leaf registrations. See [buildInvokerLambda] for the lambda shape.
   */
  private fun fillRegistrar(
    registrar: IrSimpleFunction,
    plainThunks: List<IrSimpleFunction>,
    contentThunks: List<IrSimpleFunction>,
    scopedContentThunks: List<IrSimpleFunction> = emptyList(),
    compositionLocals: List<IrProperty> = emptyList(),
    themeGetters: List<Pair<IrClass, IrProperty>> = emptyList(),
    curatedFactories: List<ResolvedFactory> = emptyList(),
    modifierCompanion: IrClassSymbol? = null,
    valueExits: List<ResolvedCuratedValueExit> = emptyList(),
    metroSpecs: Collection<MetroVmSpec> = emptyList(),
    autoFactories: List<ResolvedFactory> = emptyList(),
    omittedSlotShapes: List<OmittedSlotShape> = emptyList(),
    autoSingletons: List<Pair<Int, AutoSingletonVal>> = emptyList(),
    autoObjects: List<Pair<Int, IrClassSymbol>> = emptyList(),
    autoEnums: List<Pair<Int, AutoEnumEntry>> = emptyList(),
    lambdas: List<Pair<Int, IrFunctionExpression>> = emptyList(),
    composableGetterExits: List<Pair<Int, AutoComposableGetterExit>> = emptyList(),
    promotedSaverEnums: List<IrClass> = emptyList(),
    multiContentThunks: List<IrSimpleFunction> = emptyList(),
    scoped2ContentThunks: List<IrSimpleFunction> = emptyList(),
    autoCtors: List<Pair<String, IrConstructor>> = emptyList(),
    domainTypes: List<IrClass> = emptyList(),
    autoTypeTests: List<Pair<String, IrType>> = emptyList(),
    filePrivateRegistrars: List<IrSimpleFunction> = emptyList(),
  ): Int {
    val leaf = if (registerFn != null) plainThunks else emptyList()
    val content = if (registerContentFn != null) contentThunks else emptyList()
    // Op 18: the caller pre-gated [scopedContentThunks] on `registerScopedContent` resolving.
    val scoped = if (registerScopedContentFn != null) scopedContentThunks else emptyList()
    // Counts baseline lambdas dropped for not being self-contained after hoisting (see below).
    var droppedLambdas = 0
    var droppedUnclosed = 0
    var droppedLocalClass = 0
    var droppedFileLocalRef = 0
    registrar.body = DeclarationIrBuilder(pluginContext, registrar.symbol).irBlockBody {
      for (thunk in leaf) {
        +buildRegisterCall(registrar, thunk, registerFn!!, contentBridge = false, REG_EXIT)
      }
      for (thunk in content) {
        +buildRegisterCall(registrar, thunk, registerContentFn!!, contentBridge = true, REG_EXIT_CONTENT)
      }
      // Op 18: the same invoker machinery under `registerScopedContent`. The invoker's content parameter
      // takes the callee's own lowered `Function3<ScopeT, Composer, Int, Unit>` type ([buildInvokerLambda]
      // reads it off the thunk), so the runtime's `(Any?, Composer, Int) -> Unit` content lambda (a subtype
      // by parameter contravariance) passes through without adaptation.
      for (thunk in scoped) {
        +buildRegisterCall(registrar, thunk, registerScopedContentFn!!, contentBridge = true, REG_EXIT_SCOPED)
      }
      // Op 37: multi-content registrations (pre-gated by the caller): each invoker threads `contents[i]`
      // into the callee's i-th plain content slot.
      for (thunk in multiContentThunks) {
        +buildMultiRegisterCall(registrar, thunk)
      }
      // Op 40: arity-2 scoped content (pre-gated likewise): the invoker's content parameter is the callee's
      // own lowered `Function4` type, threaded without a cast (contravariance, as for op 18).
      for (thunk in scoped2ContentThunks) {
        +buildRegisterCall(registrar, thunk, registerScoped2ContentFn!!, contentBridge = true, REG_EXIT_SCOPED2)
      }
      // This module's CompositionLocal vals and theme getters, including the auto-collected member getters
      // (both lists pre-gated by the caller on the runtime registries being present).
      for (local in compositionLocals) +buildCompositionLocalRegisterCall(local)
      for ((cls, prop) in themeGetters) +buildGetterRegisterCall(registrar, cls, prop)
      // Curated cross-library registrations (each list pre-gated by the caller on its registry being
      // present): Modifier factories and the `Modifier` companion accessor into `HotSwanFunctionRegistry`,
      // composable value EXITs into `HotSwanValueExitRegistry`. Real-constructor and type-test invokers go
      // into the function registry too (the op-13 receiverless form).
      if (functionRegisterFn != null && functionRegistryObject != null) {
        for ((idString, ctor) in autoCtors) {
          recordRegisteredId(REG_CTOR, idString.hashCode())
          +buildRegistryRegisterCall(
            functionRegisterFn, functionRegistryObject, idString.hashCode(),
            buildCtorInvokerLambda(registrar, ctor),
          )
        }
        for ((idString, type) in autoTypeTests) {
          recordRegisteredId(REG_TYPE_TEST, idString.hashCode())
          +buildRegistryRegisterCall(
            functionRegisterFn, functionRegistryObject, idString.hashCode(),
            buildTypeTestInvokerLambda(registrar, type),
          )
        }
      }
      // Promoted-enum saver bundles: `{ hotswanEnumStateSaver(E.values()) }` under the per-enum id the
      // producer emits (`[13, id, 0]`). Skipped when hotswan-ios or the function registry is absent; the
      // stream is then rejected at install, never a crash.
      if (functionRegisterFn != null && functionRegistryObject != null) {
        for (enum in promotedSaverEnums) {
          val bundle = buildEnumSaverBundleLambda(registrar, enum) ?: continue
          val enumFq = enum.fqNameWhenAvailable?.asString() ?: continue
          +buildRegistryRegisterCall(
            functionRegisterFn, functionRegistryObject,
            "$HOTSWAN_IOS_PKG.hotswanEnumStateSaver($enumFq)".hashCode(),
            bundle,
          )
        }
      }
      for (factory in curatedFactories) {
        +buildRegistryRegisterCall(
          functionRegisterFn!!, functionRegistryObject!!, factory.id,
          buildFactoryInvokerLambda(registrar, factory),
        )
      }
      if (modifierCompanion != null) {
        +buildRegistryRegisterCall(
          functionRegisterFn!!, functionRegistryObject!!, MODIFIER_COMPANION_ID_STRING.hashCode(),
          buildObjectInvokerLambda(registrar, modifierCompanion),
        )
      }
      for (exit in valueExits) {
        +buildRegistryRegisterCall(
          valueExitRegisterFn!!, valueExitRegistryObject!!, exit.id,
          // `animate*AsState` takes the argument-carrying invoker (`args[0]` is the target, trailing
          // parameters masked); resource EXITs take the value-parameter invoker (`args[0]` is the single
          // required parameter); `collectAsState*` keep the extension-receiver invoker.
          when {
            exit.isAnimateAsState -> buildAnimateAsStateExitInvokerLambda(registrar, exit)
            exit.isRememberSaveable -> buildRememberSaveableExitInvokerLambda(registrar, exit)
            exit.receiverIsValueParam -> buildValueParamExitInvokerLambda(registrar, exit)
            // `args[0]` = Flow receiver, `args[1]` = initial, trailing parameters masked by source index.
            exit.isFlowArg -> buildFlowArgValueExitInvokerLambda(registrar, exit)
            else -> buildValueExitInvokerLambda(registrar, exit)
          },
        )
      }
      // Auto `@Composable` singleton-getter EXITs: the same op-14 registry, with an invoker that threads the
      // block's live composer into the real accessor or function (`MaterialTheme.colorScheme`).
      for ((id, entry) in composableGetterExits) {
        +buildRegistryRegisterCall(
          valueExitRegisterFn!!, valueExitRegistryObject!!, id,
          if (entry.supplied != null) {
            buildComposableArgValueExitInvokerLambda(registrar, entry)
          } else {
            buildComposableGetterExitInvokerLambda(registrar, entry)
          },
        )
      }
      // Metro view-model per-call-site specializations: the same op-14 registry; the id mirrors the
      // producer's specialized formula, so it is recorded in the id manifest too.
      for (spec in metroSpecs) {
        +buildRegistryRegisterCall(
          valueExitRegisterFn!!, valueExitRegistryObject!!, spec.idString.hashCode(),
          buildMetroVmSpecInvokerLambda(registrar, spec),
        )
      }
      // Auto op-13 entries (same registry and invoker machinery as the curated set): factories through
      // the generalized prefix/sentinel ladder; singleton `val`s, objects and enum entries as zero-argument
      // reads.
      for (factory in autoFactories) {
        +buildRegistryRegisterCall(
          functionRegisterFn!!, functionRegistryObject!!, factory.id,
          buildFactoryInvokerLambda(registrar, factory),
        )
      }
      // One static call per omitted-slot shape, for callees whose defaulted-parameter count puts the
      // sentinel ladder out of reach (`TextStyle.copy`). Same registry, same id space.
      for (shape in omittedSlotShapes) {
        +buildRegistryRegisterCall(
          functionRegisterFn!!, functionRegistryObject!!, shape.id,
          buildOmittedSlotInvokerLambda(registrar, shape),
        )
      }
      for ((id, entry) in autoSingletons) {
        +buildRegistryRegisterCall(
          functionRegisterFn!!, functionRegistryObject!!, id,
          buildSingletonValInvokerLambda(registrar, entry),
        )
      }
      for ((id, sym) in autoObjects) {
        +buildRegistryRegisterCall(
          functionRegisterFn!!, functionRegistryObject!!, id,
          buildObjectInvokerLambda(registrar, sym),
        )
      }
      for ((id, entry) in autoEnums) {
        +buildRegistryRegisterCall(
          functionRegisterFn!!, functionRegistryObject!!, id,
          buildEnumEntryInvokerLambda(registrar, entry),
        )
      }
      // Each file's own registrations of its file-private factories and `val`s.
      for (fn in filePrivateRegistrars) +irCall(fn.symbol)
      // Baseline-lambda factories, `HotSwanLambdaRegistry.register(<fp>) { _ -> <lambda> }`, when the
      // runtime registry is present.
      val lambdaRegs = if (lambdaRegisterFn != null && lambdaRegistryObject != null) lambdas else emptyList()
      for ((id, lambda) in lambdaRegs) {
        // [buildLambdaFactoryInvokerLambda] deep-copies the user lambda's body into this (synthetic
        // registrar) file, and [rebuiltLambda] returns null when the relocated body is not self-contained:
        // a residual capture `deepCopyWithSymbols` leaves dangling ([rebuiltBodyIsClosed]), which corrupts
        // the klib at the framework link, or a file-local reference that stops resolving once moved
        // ([rebuiltBodyIsLinkable]), which Kotlin/Native partial linkage turns into a
        // `throw IrLinkageError` inside a registered factory. Such lambdas are skipped: a dropped baseline
        // lambda only costs its op-19 stream (rejected at install), never linkability.
        lastHoistDrop = null
        val invoker = buildLambdaFactoryInvokerLambda(registrar, lambda) ?: run {
          droppedLambdas++
          when (lastHoistDrop) {
            LambdaHoistDrop.LOCAL_CLASS -> droppedLocalClass++
            LambdaHoistDrop.FILE_LOCAL_REF -> droppedFileLocalRef++
            else -> droppedUnclosed++ // UNCLOSED, or a shape `lambdaCaptures` refused outright
          }
          continue
        }
        +buildRegistryRegisterCall(lambdaRegisterFn!!, lambdaRegistryObject!!, id, invoker)
      }
      // One `hotSwanRegisterDomainType(X.serializer())` per `@Serializable` class, emitted last. The
      // registrar runs when `MainViewController` is created, before the composition, the first restore and
      // the reload socket, which is what `hotSwanRegisterDomainType` requires. [domainTypes] is sorted, so
      // the runtime's first-registration-wins `@SerialName` rule picks the same winner on every build.
      for (cls in domainTypes) {
        +(buildDomainTypeRegisterCall(cls) ?: continue)
      }
    }
    lastFillDroppedLambdas = droppedLambdas // surfaced in the caller's info log (accurate registered count)
    lastFillDroppedUnclosed = droppedUnclosed
    lastFillDroppedLocalClass = droppedLocalClass
    lastFillDroppedFileLocalRef = droppedFileLocalRef
    val lambdaCount =
      if (lambdaRegisterFn != null && lambdaRegistryObject != null) lambdas.size - droppedLambdas else 0
    return leaf.size + content.size + scoped.size + compositionLocals.size + themeGetters.size +
      curatedFactories.size + (if (modifierCompanion != null) 1 else 0) + valueExits.size +
      composableGetterExits.size +
      autoFactories.size + omittedSlotShapes.size + autoSingletons.size + autoObjects.size + autoEnums.size +
      lambdaCount
  }

  /**
   * Builds `HotSwanExitRegistry.register[Content](<key>, <invoker-lambda>)` for [thunk]. [key] is the
   * same [composableFunKey] [fillDispatch] computes (identical to the runtime's `hotswanFunKey(...)`); the
   * invoker comes from [buildInvokerLambda]. `HotSwanExitRegistry` is a Kotlin `object`, so it is the
   * dispatch receiver ([irGetObject]).
   */
  private fun IrBuilderWithScope.buildRegisterCall(
    registrar: IrSimpleFunction,
    thunk: IrSimpleFunction,
    registerSymbol: IrSimpleFunctionSymbol,
    contentBridge: Boolean,
    registryLabel: String,
    // [exitTargetFqName], so an external (classpath) target's key hashes its source fqName (climbing a JVM
    // file-facade parent); identical to `fqNameWhenAvailable` for every module-local thunk.
    key: Int = composableFunKey(exitTargetFqName(thunk)!!, thunk),
  ): IrExpression {
    recordRegisteredId(registryLabel, key)
    val invoker = buildInvokerLambda(registrar, thunk, contentBridge)
    val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, registerSymbol)
    for ((i, p) in registerSymbol.owner.parameters.withIndex()) {
      call.arguments[i] = when {
        p.kind == IrParameterKind.DispatchReceiver -> irGetObject(exitRegistryObject!!)
        p.name.asString() == PARAM_ID -> irInt(key)
        else -> invoker // the `invoker` value param (typed HotSwanExit[Content]Invoker)
      }
    }
    return call
  }

  /** Op 37: `HotSwanExitRegistry.registerMultiContent(<key>, <multi-invoker>)` for [thunk]. */
  private fun IrBuilderWithScope.buildMultiRegisterCall(
    registrar: IrSimpleFunction,
    thunk: IrSimpleFunction,
    key: Int = composableFunKey(exitTargetFqName(thunk)!!, thunk),
  ): IrExpression {
    recordRegisteredId(REG_EXIT_MULTI, key)
    val invoker = buildMultiContentInvokerLambda(registrar, thunk)
    val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, registerMultiContentFn!!)
    for ((i, p) in registerMultiContentFn.owner.parameters.withIndex()) {
      call.arguments[i] = when {
        p.kind == IrParameterKind.DispatchReceiver -> irGetObject(exitRegistryObject!!)
        p.name.asString() == PARAM_ID -> irInt(key)
        else -> invoker // the `invoker` value param (typed HotSwanExitMultiContentInvoker)
      }
    }
    return call
  }

  /**
   * The multi-content invoker lambda (op 37, the [HotSwanExitMultiContentInvoker] shape):
   * `(args, contents, composer, changed) -> Unit`, with body
   * `Thunk(args…, contentSlot_i = contents[i], composer, $changed)`, where `$changed` carries
   * `ParamState.Different` at every content slot (see [buildComposableCall]) and 0 for value slots.
   */
  private fun buildMultiContentInvokerLambda(
    registrar: IrSimpleFunction,
    thunk: IrSimpleFunction,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val unitType = pluginContext.irBuiltIns.unitType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val composerType = thunk.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    // `Array<Any?>`, so the sentinel fits alongside the lowered content lambdas (each read is cast or
    // sentinel-checked in [buildComposableCall]); matches the runtime typealias.
    val contentsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = pluginContext.irFactory.buildFun {
      startOffset = SYNTHETIC_OFFSET
      endOffset = SYNTHETIC_OFFSET
      name = Name.special("<anonymous>")
      visibility = DescriptorVisibilities.LOCAL
      returnType = unitType
      origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
    }
    lambdaFn.parent = registrar
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val contentsParam = lambdaFn.addValueParameter {
      name = Name.identifier("contents")
      type = contentsArrayType
    }
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    }
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      +buildComposableCall(thunk, argsParam, composerParam, contentParam = null, contentsParam = contentsParam)
      +irReturnUnit()
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(4)
        .typeWith(argsArrayType, contentsArrayType, composerType, intType, unitType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * Builds the stored EXIT invoker lambda, whose body is the call [buildComposableCall] emits, fed from the
   * lambda's own parameters:
   *  - leaf: `(args, composer, changed) -> Unit` ([HotSwanExitInvoker]);
   *  - content: `(args, content, composer, changed) -> Unit` ([HotSwanExitContentInvoker], also used for
   *    the op-18 and op-40 scoped contents).
   * The lambda's `changed` parameter only matches the invoker arity: the callee sees the word
   * [buildComposableCall] bakes in, so content-slot `$changed` can only be controlled here, not in the
   * runtime.
   */
  private fun buildInvokerLambda(
    registrar: IrSimpleFunction,
    thunk: IrSimpleFunction,
    contentBridge: Boolean,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val unitType = pluginContext.irBuiltIns.unitType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType) // Array<Any?>
    val composerType = thunk.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    // For a content thunk, reuse the callee's content parameter type (the lowered
    // `Function2<Composer,Int,Unit>` for `@Composable () -> Unit`), so the invoker's `content` type matches
    // both the invoker typealias and the callee. It goes through the same erasure as the call itself, so
    // scoped content over the callee's own type parameter (`@Composable (T) -> Unit`) leaves no dangling
    // `T` in the registrar's file and still equals the callee's substituted content slot.
    val contentType = if (contentBridge) {
      val declared = thunk.parameters.first { isContentLambdaParam(it) }.type
      val erasure = typeParamErasure(thunk).orEmpty()
      if (erasure.isEmpty()) {
        declared
      } else {
        substituteTotally(
          declared,
          erasure.keys,
          IrTypeSubstitutor(erasure.mapValues { (_, t) -> makeTypeProjection(t, Variance.INVARIANT) }),
        )
      }
    } else {
      null
    }

    val lambdaFn = pluginContext.irFactory.buildFun {
      startOffset = SYNTHETIC_OFFSET
      endOffset = SYNTHETIC_OFFSET
      name = Name.special("<anonymous>")
      visibility = DescriptorVisibilities.LOCAL
      returnType = unitType
      origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
    }
    lambdaFn.parent = registrar

    // Parameter order must match the invoker typealias exactly:
    //   leaf    HotSwanExitInvoker        = (args, composer, changed) -> Unit
    //   content HotSwanExitContentInvoker = (args, content, composer, changed) -> Unit
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val contentParam = contentType?.let { ct ->
      lambdaFn.addValueParameter {
        name = Name.identifier("content")
        type = ct
      }
    }
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    } // unused (baked $changed=0)

    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      +buildComposableCall(thunk, argsParam, composerParam, contentParam)
      +irReturnUnit() // FunctionN body returns Unit; the Unit-@Composable call above is a statement.
    }

    val invokerType = if (contentType != null) {
      pluginContext.irBuiltIns.functionN(4).typeWith(argsArrayType, contentType, composerType, intType, unitType)
    } else {
      pluginContext.irBuiltIns.functionN(3).typeWith(argsArrayType, composerType, intType, unitType)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = invokerType,
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * The enum behind a [RememberSaveablePromoter]-promoted call at [expression]
   * (`rememberSaveable(saver = hotswanEnumStateSaver(E.values())) { … }`), or null. Mirrors the producer's
   * recognition (function name and package, argument = the enum's synthetic `values()`), so every
   * per-enum bundle id the producer emits has a registered bundle.
   */
  private fun promotedSaverEnum(expression: IrCall): IrClass? = runCatching {
    val callee = expression.symbol.owner
    if (callee.name.asString() != REMEMBER_SAVEABLE_NAME) return@runCatching null
    val calleePkg = (callee.parent as? IrPackageFragment)?.packageFqName?.asString()
    if (calleePkg != REMEMBER_SAVEABLE_PKG) return@runCatching null
    val saverCall = expression.arguments.filterIsInstance<IrCall>().firstOrNull {
      it.symbol.owner.name.asString() == "hotswanEnumStateSaver"
    } ?: return@runCatching null
    val saverPkg = (saverCall.symbol.owner.parent as? IrPackageFragment)?.packageFqName?.asString()
    if (saverPkg != HOTSWAN_IOS_PKG) return@runCatching null
    val valuesCall = saverCall.arguments.filterIsInstance<IrCall>().singleOrNull() ?: return@runCatching null
    if (valuesCall.symbol.owner.name.asString() != "values") return@runCatching null
    (valuesCall.symbol.owner.parent as? IrClass)?.takeIf { it.kind == ClassKind.ENUM_CLASS }
  }.getOrNull()

  /**
   * The top-level CompositionLocal property behind a `SomeLocal.current` read at [expression], or null.
   * Mirrors the producer's op-10 admission (a `.current` getter whose dispatch receiver is a top-level
   * CompositionLocal val read), so a consumed foreign local registers like a declared one.
   */
  private fun consumedCompositionLocalProperty(expression: IrCall): IrProperty? = runCatching {
    val getter = expression.symbol.owner
    if (getter.name.asString() != "<get-current>") return@runCatching null
    val receiver = expression.arguments.firstOrNull() as? IrCall ?: return@runCatching null
    val prop = receiver.symbol.owner.correspondingPropertySymbol?.owner ?: return@runCatching null
    if (isTopLevelCompositionLocalVal(prop)) return@runCatching prop
    // The foreign case: a library local (`LocalClipboardManager`) has an `IrExternalPackageFragment`
    // parent, which [isTopLevelCompositionLocalVal]'s `parent is IrFile` gate (right for the declaration
    // walk) rejects. Same gates otherwise, plus public only: the generated registrar calls the getter
    // across modules, and only a public top-level symbol is linkable from here.
    val cl = compositionLocalClass ?: return@runCatching null
    if (prop.parent !is IrExternalPackageFragment) return@runCatching null
    if (prop.isVar || prop.visibility != DescriptorVisibilities.PUBLIC) return@runCatching null
    if (prop.fqNameWhenAvailable == null) return@runCatching null
    val foreignGetter = prop.getter ?: return@runCatching null
    if (!foreignGetter.returnType.isSubtypeOfClass(cl)) return@runCatching null
    prop
  }.getOrNull()

  /**
   * `true` if [p] is a top-level, public or internal `val` whose type conforms to
   * `androidx.compose.runtime.CompositionLocal` (including `ProvidableCompositionLocal`, by subtype check).
   * The registrar registers these into `HotSwanCompositionLocalRegistry` so the interpreter can resolve
   * `LocalX.current` reads by id.
   */
  private fun isTopLevelCompositionLocalVal(p: IrProperty): Boolean {
    val cl = compositionLocalClass ?: return false
    if (p.parent !is IrFile) return false
    if (p.isVar) return false
    if (p.visibility != DescriptorVisibilities.PUBLIC && p.visibility != DescriptorVisibilities.INTERNAL) {
      return false
    }
    if (p.fqNameWhenAvailable == null) return false
    val getter = p.getter ?: return false
    return runCatching { getter.returnType.isSubtypeOfClass(cl) }.getOrDefault(false)
  }

  /**
   * The bounded theme-getter set: for each class `C` that is the type argument of a registered
   * CompositionLocal (`LocalColors: CompositionLocal<Colors>` -> `Colors`), every public `val` of `C`
   * (backed or computed) whose getter takes only a dispatch receiver (extension receivers and lowered
   * `$composer` getters cannot be a `(Any?) -> Any?` invoker). Only classes reachable from this module's
   * locals are walked. Best-effort: a cross-module lazy-IR failure yields no getters, never a broken
   * compile.
   */
  private fun deriveThemeGetterProps(locals: List<IrProperty>): List<Pair<IrClass, IrProperty>> =
    runCatching {
      val classes = LinkedHashSet<IrClass>()
      for (local in locals) {
        val t = local.getter?.returnType as? IrSimpleType ?: continue
        val arg = (t.arguments.firstOrNull() as? IrTypeProjection)?.type ?: continue
        val cls = arg.classOrNull?.owner ?: continue
        if (cls.typeParameters.isNotEmpty()) continue // a generic C's defaultType would leak type params
        if (cls.fqNameWhenAvailable == null) continue
        classes.add(cls)
      }
      val out = ArrayList<Pair<IrClass, IrProperty>>()
      for (cls in classes) {
        for (prop in cls.properties) {
          if (prop.isVar) continue
          if (prop.visibility != DescriptorVisibilities.PUBLIC) continue
          val getter = prop.getter ?: continue
          if (getter.parameters.any { it.kind != IrParameterKind.DispatchReceiver }) continue
          out.add(cls to prop)
        }
      }
      out
    }.getOrDefault(emptyList())

  /**
   * Builds `HotSwanCompositionLocalRegistry.register(<id>, <LocalVal>)` for [local]. The id contract,
   * shared with the op-stream producer, is `"<property fqName>".hashCode()` (for example
   * `"com.example.theme.LocalColors".hashCode()`), identical on the plugin JVM and the Kotlin/Native
   * runtime. The local itself is a plain call to the val's getter.
   */
  private fun IrBuilderWithScope.buildCompositionLocalRegisterCall(local: IrProperty): IrExpression {
    val id = local.fqNameWhenAvailable!!.asString().hashCode()
    recordRegisteredId(REG_COMPOSITION_LOCAL, id)
    val getterCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, local.getter!!.symbol)
    val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, compositionLocalRegisterFn!!)
    for ((i, p) in compositionLocalRegisterFn.owner.parameters.withIndex()) {
      call.arguments[i] = when {
        p.kind == IrParameterKind.DispatchReceiver -> irGetObject(compositionLocalRegistryObject!!)
        p.name.asString() == PARAM_ID -> irInt(id)
        else -> getterCall // the `local` value param (typed CompositionLocal<*>)
      }
    }
    return call
  }

  /**
   * Builds `HotSwanGetterRegistry.register(<id>) { recv -> (recv as C).<prop> }` for a theme-token
   * property. The id contract, shared with the producer, is `"<C fqName>.<propName>".hashCode()` (for
   * example `"com.example.theme.Colors.primaryText".hashCode()`).
   */
  private fun IrBuilderWithScope.buildGetterRegisterCall(
    registrar: IrSimpleFunction,
    cls: IrClass,
    prop: IrProperty,
  ): IrExpression {
    val id = "${cls.fqNameWhenAvailable!!.asString()}.${prop.name.asString()}".hashCode()
    recordRegisteredId(REG_GETTER, id)
    val getterLambda = buildGetterLambda(registrar, cls, prop)
    val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, getterRegisterFn!!)
    for ((i, p) in getterRegisterFn.owner.parameters.withIndex()) {
      call.arguments[i] = when {
        p.kind == IrParameterKind.DispatchReceiver -> irGetObject(getterRegistryObject!!)
        p.name.asString() == PARAM_ID -> irInt(id)
        else -> getterLambda // the `getter` value param (typed (Any?) -> Any?)
      }
    }
    return call
  }

  /**
   * The stored getter invoker `{ recv: Any? -> (recv as C).<prop> }`. [cls] is the anchor from
   * [getterHopAnchorClass], so the same emission serves a member `val` (the cast lands on the dispatch
   * receiver) and a top-level extension `val C.x` (it lands on the extension receiver). The cast is
   * star-projected (`recv as State<*>`) so a generic receiver class never leaks its type parameters into the
   * lambda, and a return typed by the class's type parameter (`State<T>.value: T`) is erased to `Any?`.
   */
  private fun buildGetterLambda(
    registrar: IrSimpleFunction,
    cls: IrClass,
    prop: IrProperty,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val recvParam = lambdaFn.addValueParameter {
      name = Name.identifier("recv")
      type = anyNType
    }
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val getter = prop.getter!!
      val getterCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, getter.symbol)
      for ((i, p) in getter.parameters.withIndex()) {
        // [getterHopAnchorClass] admitted exactly one parameter, a receiver: dispatch for a member `val`,
        // extension for a top-level `val C.x`. Both take the same cast, because [cls] is the class the
        // incoming `Any?` must be in either case: the declaring class, or the receiver type.
        if (p.kind == IrParameterKind.DispatchReceiver || p.kind == IrParameterKind.ExtensionReceiver) {
          getterCall.arguments[i] = irAs(irGet(recvParam), cls.symbol.starProjectedType)
        }
      }
      if (getterCall.type.classifierOrNull is IrTypeParameterSymbol) getterCall.type = anyNType
      +irReturn(getterCall)
    }
    val fnType = pluginContext.irBuiltIns.functionN(1).typeWith(anyNType, anyNType)
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = fnType,
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  // ── Curated cross-library fills (Modifier factories, State getter, composable value EXITs) ──────────

  /**
   * One curated Modifier-factory registration. [declaredParamFqs] is the overload's full declared
   * parameter list: it picks the overload (`padding(Dp, Dp)` is the horizontal/vertical one) and, with the
   * extension receiver prepended, forms the id signature, so one id serves every call arity.
   * [requiredCount] is the number of leading parameters without defaults; the invoker serves every
   * positional prefix at least that long ([buildFactoryInvokerLambda]). A non-null [memberOfFq] means a
   * member of that class (`Modifier.then`), whose dispatch receiver is `args[0]` but not part of the id.
   */
  private data class CuratedFactorySpec(
    val pkg: String,
    val name: String,
    val declaredParamFqs: List<String>,
    val requiredCount: Int = declaredParamFqs.size,
    val memberOfFq: String? = null,
    /**
     * Non-null for a member extension of [memberOfFq] with this extension-receiver type (`RowScope`'s
     * `Modifier.weight`, the scope-member shape op-18 content bodies call). The dispatch receiver (the
     * scope) is `args[0]`, the extension receiver `args[1]`, and user arguments start at `args[2]`,
     * matching the producer's two-receiver `registeredCallOps` layout. The id uses the member formula:
     * fqName `<memberOfFq>.<name>`, signature = extension-receiver type first, then the declared parameters.
     */
    val memberExtensionFq: String? = null,
  )

  /**
   * A curated composable value-EXIT spec (`stateFlow.collectAsStateWithLifecycle()`). The op-14 id is
   * receiver-only, `"<fqName>(<receiverFq>)"`, not the full declared signature op 13 uses: the producer
   * (`composableValueCallOps`) bails whenever a user argument is supplied, so `argCount` is always 1 and the
   * registered invoker masks every declared user parameter through `$default`. [declaredParamFqs] (all
   * defaulted in the curated APIs) only picks the overload, e.g.
   * `collectAsStateWithLifecycle(lifecycleOwner…)` over the sibling that requires a `Lifecycle`.
   */
  private data class CuratedValueExitSpec(
    val pkg: String,
    val name: String,
    val receiverFq: String,
    val declaredParamFqs: List<String>,
  )

  /**
   * A curated value EXIT whose "receiver" is its single value parameter: `stringResource(StringResource)`,
   * `painterResource(DrawableResource)`. The id is still receiver-only, `"<pkg>.<name>(<paramFq>)"`; the
   * producer ([resourceValueCallOps]) pushes the resource as `args[0]`. [returnFq] pins the overload, and
   * only the overload without vararg `formatArgs` is admitted.
   */
  private data class CuratedValueParamExitSpec(
    val pkg: String,
    val name: String,
    val paramFq: String,
    val returnFq: String,
  )

  /**
   * A curated `animate*AsState(target)` value-EXIT spec (`animateColorAsState(Color[, AnimationSpec,
   * label, finishedListener]): State<Color>`). The argument-carrying op-14 shape: the first source value
   * parameter is the supplied target ([targetFq]) from `args[0]`, and every trailing parameter is defaulted
   * and masked through the callee's `$default` ([buildAnimateAsStateExitInvokerLambda]). The id is
   * `"<pkg>.<name>(<targetFq>)"`, identical to the producer's [animateAsStateValueCallOps]. The hidden
   * deprecated overload without `label` is excluded (resolution filters `@Deprecated`).
   */
  private data class CuratedAnimateAsStateSpec(
    val pkg: String,
    val name: String,
    val targetFq: String,
  )

  /**
   * A curated Flow-receiver collect exit with an initial value (`Flow<T>.collectAsStateWithLifecycle(
   * initialValue, …)`, `Flow<T>.collectAsState(initial, …)`): `args[0]` is the Flow, `args[1]` the initial
   * value, trailing parameters masked ([buildFlowArgValueExitInvokerLambda]). The id is
   * `"<pkg>.<name>(kotlinx.coroutines.flow.Flow,<initialParamToken>)"` ([bareTpTokenOrFq]).
   *
   * [declaredParamFqs] (the parameter types after the initial value) pins the overload, because the id
   * cannot tell same-receiver overloads apart: lifecycle-runtime-compose also ships an overload with a
   * required `lifecycle: Lifecycle` under the same id, which would run with an unmaskable dead placeholder
   * and crash. [resolveCuratedFlowArgTarget] applies the pin; the producer's `flowArgValueCallOps` mirrors
   * it.
   */
  private data class CuratedFlowArgValueExitSpec(
    val pkg: String,
    val name: String,
    val declaredParamFqs: List<String>,
  )

  /**
   * One registrable call shape of [fn]: the ascending [omitted] source-parameter indices are left unset on
   * the emitted `IrCall` (the backend's default-argument lowering runs the callee's own defaults for them),
   * and every other parameter is filled from `args` in declaration order. [id] is
   * `"<contract>@<omitted joined by ','>".hashCode()`, identical to `OpStreamProducer.omittedSlotFnId`, so
   * a stream and its registration meet on the shape rather than on a shared numeric cap.
   */
  private class OmittedSlotShape(
    val id: Int,
    val fn: IrSimpleFunction,
    val omitted: List<Int>,
    val receiverCount: Int,
  )

  /**
   * A resolved registered-factory entry and its contract id: curated (the Modifier shortlist, with
   * [receiverCount] 1, or 2 for a scope-member extension with dispatch `args[0]` and extension `args[1]`)
   * or auto-collected ([receiverCount] 0 for a receiverless top-level factory such as `tween`, whose
   * `args[0]` is the first user argument).
   */
  private class ResolvedFactory(
    val id: Int,
    val idString: String,
    val fn: IrSimpleFunction,
    val requiredCount: Int,
    val receiverCount: Int = 1,
  )

  /**
   * A collected singleton-`val` read: [property]'s getter on [ownerObject] (an `object` or companion
   * member) or receiverless (a top-level `val`). [idString] is the producer's `"<owner>.<name>()"`
   * contract. For a `Res.string.foo` accessor, an extension property on a generated object,
   * [extensionReceiverObject] holds that object ([buildSingletonValInvokerLambda]).
   */
  private class AutoSingletonVal(
    val idString: String,
    val property: IrProperty,
    val ownerObject: IrClassSymbol?,
    val extensionReceiverObject: IrClassSymbol? = null,
  )

  /** A collected enum-entry push (`"<enum fq>.<entry>()"` -> `{ _ -> ENTRY }`). */
  private class AutoEnumEntry(val entry: IrEnumEntrySymbol, val enumType: IrType)

  /**
   * A collected `@Composable` singleton-`val` getter (`MaterialTheme.colorScheme`, `AppTheme.typography`)
   * registered as a zero-argument op-14 value EXIT under `"<owner>.<name>()"`. [getter] is the lowered
   * accessor taken from the call site, which carries `$composer` (the dependency-resolved declaration
   * does not); [ownerObject] is null for a top-level `@Composable val`.
   */
  private class AutoComposableGetterExit(
    val idString: String,
    val getter: IrSimpleFunction,
    val ownerObject: IrClassSymbol?,
    /** The source-parameter indices this call shape supplies, or null for the all-omitted families. */
    val supplied: Set<Int>? = null,
  )

  /**
   * A classpath-resolved curated composable value EXIT and its contract id. [receiverIsValueParam] selects
   * the invoker shape: false is the `collectAsState*` extension-receiver form
   * ([buildValueExitInvokerLambda] feeds `args[0]` into the extension receiver and masks every user
   * parameter); true is the `stringResource`/`painterResource` value-parameter form
   * ([buildValueParamExitInvokerLambda] feeds `args[0]` into the single required parameter).
   */
  private class ResolvedCuratedValueExit(
    val id: Int,
    val idString: String,
    val fn: IrSimpleFunction,
    val receiverIsValueParam: Boolean = false,
    val isAnimateAsState: Boolean = false,
    val isRememberSaveable: Boolean = false,
    val suppliedLeading: Int = 1,
    /** The saver-carrying `rememberSaveable` form: `args[0]` = init, `args[1]` = saver; only the key is masked. */
    val carriesSaver: Boolean = false,
    /** The Flow-receiver argument-carrying form: `args[0]` = receiver, `args[1]` = initial. */
    val isFlowArg: Boolean = false,
  )

  /**
   * The producer's op-13 `registeredFnId` contract string, identical to `OpStreamProducer.registeredFnId`:
   * `"<fqName>(<declared parameter classFqs, extension receiver first>)"`. One id per declaration; only
   * `argCount` varies. A top-level function's fqName climbs past a file-facade class parent (a classpath
   * top-level function is parented to `…Kt`, which must not leak into the id); a member function uses its
   * class's fqName, its dispatch receiver being `args[0]` but not in the signature. A file-private
   * declaration gets its file's salt appended ([filePrivateIdSuffix]).
   */
  private fun registeredContractIdString(fn: IrSimpleFunction): String? {
    val fq = if (fn.parameters.any { it.kind == IrParameterKind.DispatchReceiver }) {
      val cls = (fn.parent as? IrClass)?.fqNameWhenAvailable?.asString() ?: return null
      "$cls.${fn.name.asString()}"
    } else {
      var parent = fn.parent
      if (parent is IrClass) parent = parent.parent // climb past a file-facade class (classpath-deserialized)
      val pkg = (parent as? IrPackageFragment)?.packageFqName?.asString() ?: return null
      if (pkg.isEmpty()) fn.name.asString() else "$pkg.${fn.name.asString()}"
    }
    val types = ArrayList<String>()
    fn.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
      ?.let { types += it.type.classFqName?.asString() ?: return null }
    // A bare type-parameter regular parameter renders the identity token (`?<idx>` / `?c<idx>`, see
    // [bareTpTokenOrFq]): Kotlin/Native allows same-arity overloads that differ only in bare
    // type-parameter layout, and one shared token would cross-wire them. Mirrored by the producer's
    // `loweredParamTypeName`.
    for (p in fn.hotswanSourceValueParams()) types += bareTpTokenOrFq(p)
    return "$fq(${types.joinToString(",")})" + (filePrivateIdSuffix(fn) ?: return null)
  }

  /**
   * The supplied source-parameter indices of [call] on [callee], or null when the shape can never be
   * registered: an omitted parameter without a real default (a vararg) cannot be left unset on a
   * synthesized `IrCall`, and the raw `Regular` list the invoker indexes must agree with the source list
   * the id's positions come from. Mirrors the producer's `call.argumentFor(p) != null` test.
   */
  private fun suppliedSourceParamIndices(callee: IrSimpleFunction, call: IrCall): Set<Int>? = runCatching {
    val source = callee.hotswanSourceValueParams()
    if (source.size != callee.parameters.count { it.kind == IrParameterKind.Regular }) return@runCatching null
    val supplied = LinkedHashSet<Int>()
    for ((i, p) in source.withIndex()) {
      val idx = callee.parameters.indexOf(p)
      if (idx < 0) return@runCatching null
      if (call.arguments.getOrNull(idx) != null) {
        supplied.add(i)
      } else if (!isOmittableParam(p)) {
        return@runCatching null // an omitted non-defaulted param: the unset slot would be illegal IR
      }
    }
    supplied
  }.getOrNull()

  /**
   * Whether a parameter may be left unset on a synthesized call: `hasDefaultValueCompat()`, the predicate the
   * producer also uses, rather than [isDefaultedSourceParam], whose `isAssignable` signal is a lowering
   * artifact, not proof of a real default (leaving such a slot unset would be illegal IR). It walks
   * overridden parameters too, as the backend's default-argument lowering does.
   */
  private fun isOmittableParam(p: IrValueParameter): Boolean = p.hasDefaultValueCompat()

  /**
   * The registrable shapes for one auto factory: the observed sets first (what the producer emits from this
   * compile, so they must win the shared budget; the caller stops at the cap), then their one-argument
   * neighbourhood. The neighbourhood keeps the fast path working when the user adds or drops one named
   * argument at a covered `.copy(…)`, since only shapes compiled into the shipped registrar can install. It
   * is Hamming distance 1 rather than the powerset of the union, which would be `2^|union|`; this form is
   * `|observed| × (|set| + |union|)`.
   *
   * Contiguous prefixes (`{}`, `{0}`, `{0,1}`, …) are skipped: the producer serves them with the plain id
   * and a short `argCount`. Returns empty for callees with at most [MAX_SENTINEL_MASKABLE_DEFAULTED]
   * defaulted parameters, which the sentinel ladder already covers in one registration.
   */
  private fun omittedSlotShapes(
    contract: String,
    fn: IrSimpleFunction,
    observed: Set<Set<Int>>,
  ): List<OmittedSlotShape> = runCatching {
    val source = fn.hotswanSourceValueParams()
    if (source.count { isOmittableParam(it) } <= MAX_SENTINEL_MASKABLE_DEFAULTED) {
      return@runCatching emptyList()
    }
    if (source.size != fn.parameters.count { it.kind == IrParameterKind.Regular }) {
      return@runCatching emptyList() // the invoker indexes raw Regular params, so the two lists must agree
    }
    val receiverCount = fn.parameters.count {
      it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.ExtensionReceiver
    }
    val union = observed.flatten().toSortedSet()
    val shapes = LinkedHashSet<Set<Int>>(observed) // observed first: they own the budget
    for (o in observed) {
      for (s in o) shapes.add(o - s) // the user deletes one named argument
      for (s in union) if (s !in o) shapes.add(o + s) // …or adds one the module already names
    }
    shapes.mapNotNull { supplied ->
      // A contiguous prefix has no mid-omission, so the producer emits the plain contract id for it.
      if (supplied == (0 until supplied.size).toSet()) return@mapNotNull null
      val omitted = source.indices.filter { it !in supplied }
      if (omitted.isEmpty()) return@mapNotNull null // full arity: the plain contract id already serves it
      if (omitted.any { !isOmittableParam(source[it]) }) return@mapNotNull null
      OmittedSlotShape(
        "$contract@${omitted.joinToString(",")}".hashCode(),
        fn,
        omitted,
        receiverCount,
      )
    }
  }.getOrNull() ?: emptyList()

  /**
   * The stored one-shape invoker `{ args -> Fn([args[0] as R,] args[base+j] as Tsj, …) }`, leaving every
   * [OmittedSlotShape.omitted] slot unset, which is how FIR2IR represents an omitted defaulted argument, so
   * the backend routes it through the callee's `$default` bridge. A plain function's `$default` synthetic
   * is a backend artifact an IR plugin cannot reference (klibs serialize none), so the runtime mask used
   * for `@Composable` callees is unavailable; pinning the shape in the id gives one static call instead.
   * Receivers are laid out as in [buildFactoryInvokerLambda]; user arguments follow, supplied ones only.
   */
  private fun buildOmittedSlotInvokerLambda(
    registrar: IrSimpleFunction,
    shape: OmittedSlotShape,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, shape.fn.symbol)
      val slot = eraseTypeArguments(call, shape.fn) // bound-respecting; `Any?` where no bound is sound
      var regularIdx = 0
      var suppliedIdx = 0
      for ((i, p) in shape.fn.parameters.withIndex()) {
        when (p.kind) {
          IrParameterKind.DispatchReceiver -> call.arguments[i] = irAs(arrayGet(argsParam, 0), slot(p.type))
          IrParameterKind.ExtensionReceiver ->
            call.arguments[i] = irAs(arrayGet(argsParam, shape.receiverCount - 1), slot(p.type))
          IrParameterKind.Regular -> {
            if (regularIdx !in shape.omitted) {
              call.arguments[i] = irAs(arrayGet(argsParam, shape.receiverCount + suppliedIdx), slot(p.type))
              suppliedIdx++
            }
            regularIdx++
          }
          else -> {} // context receivers never pass admission
        }
      }
      if (shape.fn.typeParameters.isNotEmpty()) call.type = anyNType // a T-referencing return is erased
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(1).typeWith(argsArrayType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * One `internal fun hotSwanFilePrivates$<salt>()` per file declaring a registered file-private factory,
   * omitted-slot shape, `val` or composable EXIT (or holding a lambda that references them), added to that
   * file and holding their registrations; the module registrar calls each one. A private's klib signature
   * is anchored to its file, so the registrar's own file cannot reference it (the app's final link would
   * stub those references); from its own file it is an ordinary reference, and the function itself is
   * internal. The name carries the same salt as the ids, so each file gets one name.
   */
  private fun buildFilePrivateRegistrars(
    factories: List<ResolvedFactory>,
    shapes: List<OmittedSlotShape>,
    singletons: List<Pair<Int, AutoSingletonVal>>,
    lambdas: List<Triple<Int, IrFunctionExpression, IrFile>> = emptyList(),
    exits: FilePrivateExits = FilePrivateExits(emptyList()),
  ): List<IrSimpleFunction> {
    class Regs {
      val factories = ArrayList<ResolvedFactory>()
      val shapes = ArrayList<OmittedSlotShape>()
      val singletons = ArrayList<Pair<Int, AutoSingletonVal>>()
      val lambdas = ArrayList<Pair<Int, IrFunctionExpression>>()
      val exits = ArrayList<IrSimpleFunction>()
    }
    val byFile = LinkedHashMap<IrFile, Regs>()
    fun regsOf(decl: IrDeclaration): Regs? =
      runCatching { decl.fileOrNull }.getOrNull()?.let { byFile.getOrPut(it) { Regs() } }
    for (f in factories) if (isFilePrivate(f.fn)) regsOf(f.fn)?.factories?.add(f)
    for (s in shapes) if (isFilePrivate(s.fn)) regsOf(s.fn)?.shapes?.add(s)
    for (e in singletons) if (isFilePrivate(e.second.property)) regsOf(e.second.property)?.singletons?.add(e)
    for ((id, lambda, home) in lambdas) byFile.getOrPut(home) { Regs() }.lambdas.add(id to lambda)
    for (t in exits.all) regsOf(t)?.exits?.add(t)
    ownFileHoistedLambdas = 0
    ownFileDroppedLambdas = 0
    ownFileExits = 0
    return byFile.map { (file, regs) ->
      val fn = pluginContext.irFactory.buildFun {
        startOffset = SYNTHETIC_OFFSET
        endOffset = SYNTHETIC_OFFSET
        name = Name.identifier(FILE_PRIVATES_FN_PREFIX + DeltaFileLocalPromotion.saltOf(file.fileEntry.name))
        visibility = DescriptorVisibilities.INTERNAL
        returnType = pluginContext.irBuiltIns.unitType
      }
      fn.parent = file
      file.declarations += fn
      fn.body = DeclarationIrBuilder(pluginContext, fn.symbol).irBlockBody {
        for (f in regs.factories) {
          +buildRegistryRegisterCall(functionRegisterFn!!, functionRegistryObject!!, f.id, buildFactoryInvokerLambda(fn, f))
        }
        for (s in regs.shapes) {
          +buildRegistryRegisterCall(functionRegisterFn!!, functionRegistryObject!!, s.id, buildOmittedSlotInvokerLambda(fn, s))
        }
        for ((id, e) in regs.singletons) {
          +buildRegistryRegisterCall(functionRegisterFn!!, functionRegistryObject!!, id, buildSingletonValInvokerLambda(fn, e))
        }
        for ((id, lambda) in regs.lambdas) {
          val invoker = buildLambdaFactoryInvokerLambda(fn, lambda, homeFile = file)
          if (invoker == null) {
            ownFileDroppedLambdas++
            continue
          }
          +buildRegistryRegisterCall(lambdaRegisterFn!!, lambdaRegistryObject!!, id, invoker)
          ownFileHoistedLambdas++
        }
        for (t in regs.exits) {
          val key = filePrivateExitKey(t) ?: continue
          val calls = listOfNotNull(
            when {
              t in exits.multi -> registerMultiContentFn?.let { buildMultiRegisterCall(fn, t, key) }
              t in exits.scoped2 -> registerScoped2ContentFn?.let { buildRegisterCall(fn, t, it, true, REG_EXIT_SCOPED2, key) }
              t in exits.scoped -> registerScopedContentFn?.let { buildRegisterCall(fn, t, it, true, REG_EXIT_SCOPED, key) }
              t in exits.content -> registerContentFn?.let { buildRegisterCall(fn, t, it, true, REG_EXIT_CONTENT, key) }
              else -> null
            },
            // A leaf, or a content thunk whose content a call may omit (the leaf form carries the sentinel).
            if (t in exits.leaf || t in exits.omittable) registerFn?.let { buildRegisterCall(fn, t, it, false, REG_EXIT, key) } else null,
          )
          calls.forEach { +it }
          if (calls.isNotEmpty()) ownFileExits++
        }
      }
      fn
    }
  }

  /** The salted EXIT id of a file-private composable: its key string plus its file's salt, the producer's formula. */
  private fun filePrivateExitKey(thunk: IrSimpleFunction): Int? {
    val suffix = filePrivateIdSuffix(thunk) ?: return null
    return (composableFunKeyString(exitTargetFqName(thunk) ?: return null, thunk) + suffix).hashCode()
  }

  /** File-private EXIT thunks by shape: the module partition's rules (`hasContentLambdaParam`, the content-shape splits). */
  private inner class FilePrivateExits(val all: List<IrSimpleFunction>) {
    val multi = HashSet<IrSimpleFunction>()
    val scoped2 = HashSet<IrSimpleFunction>()
    val scoped = HashSet<IrSimpleFunction>()
    val content = HashSet<IrSimpleFunction>()
    val leaf = HashSet<IrSimpleFunction>()
    val omittable = HashSet<IrSimpleFunction>()
    init {
      for (t in all) {
        val contentParams = t.parameters.filter { isContentLambdaParam(it) }
        when {
          contentParams.isEmpty() -> leaf += t
          contentParams.size > 1 -> multi += t
          isScoped2ContentShape(contentParamOf(t)) -> scoped2 += t
          isScopedContentShape(contentParamOf(t)) -> scoped += t
          else -> content += t
        }
        if ((t in content || t in scoped || t in scoped2) && defaultOmittedObject != null && intOrFn != null &&
          t.parameters.any { it.name.asString().startsWith(PARAM_DEFAULT) } && isDefaultedSourceParam(contentParamOf(t))
        ) {
          omittable += t
        }
      }
    }
  }

  /**
   * The file an op-19 factory must be hoisted into, or null for the registrar's own: the lambda's file when
   * its body references a top-level private of that file (which does not link from the registrar's file)
   * and links once hoisted there. Decided on the original tree with the same walk the rebuilt copy is
   * checked with; the producer applies the same rule, so both halves agree on which lambdas convert.
   */
  private fun ownFileHomeOf(lambda: IrFunctionExpression): IrFile? = runCatching {
    val fn = lambda.function
    val body = fn.body ?: return@runCatching null
    val file = fn.fileOrNull ?: return@runCatching null
    val home = if (rebuiltBodyIsLinkable(fn, body)) null else file.takeIf { rebuiltBodyIsLinkable(fn, body, homeFile = it) }
    lastHoistDrop = null
    home
  }.getOrNull()

  /** A fresh local lambda shell parented to [registrar], the shared `buildFun` boilerplate of every invoker. */
  private fun newInvokerLambdaShell(registrar: IrSimpleFunction, retType: IrType): IrSimpleFunction =
    pluginContext.irFactory.buildFun {
      startOffset = SYNTHETIC_OFFSET
      endOffset = SYNTHETIC_OFFSET
      name = Name.special("<anonymous>")
      visibility = DescriptorVisibilities.LOCAL
      returnType = retType
      origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
    }.also { it.parent = registrar }

  /**
   * Resolves every curated Modifier factory present on this classpath. The id contract (shared with the
   * op-stream producer, see [registeredContractIdString]) looks like
   * `"androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp)"`.
   * An entry that does not resolve is skipped with one log, never a build failure.
   */
  private fun resolveCuratedFactories(): List<ResolvedFactory> {
    val out = ArrayList<ResolvedFactory>()
    for (spec in CURATED_MODIFIER_FACTORIES) {
      val fn = runCatching { resolveCuratedFactoryTarget(spec) }.getOrNull()
      val idString = fn?.let { registeredContractIdString(it) }
      if (fn == null || idString == null) {
        trace(
          "curated Modifier factory `${spec.memberOfFq ?: spec.pkg}.${spec.name}" +
            "(${spec.declaredParamFqs.joinToString(",")})` did not resolve on this classpath — skipped.",
        )
        continue
      }
      val receiverCount = fn.parameters.count {
        it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.ExtensionReceiver
      }
      out.add(ResolvedFactory(idString.hashCode(), idString, fn, spec.requiredCount, receiverCount))
    }
    return out
  }

  /**
   * Resolves a collected auto factory into a registrable entry, or null (skipped quietly).
   * [ResolvedFactory.requiredCount] is the index after the last non-defaulted regular parameter (the
   * minimal legal positional prefix, the producer's trailing-shortening bound); every omittable parameter
   * must carry a real default, and the `args.size` discriminator is required when any ladder branch exists.
   */
  private fun resolveAutoFactory(idString: String, fn: IrSimpleFunction): ResolvedFactory? = runCatching {
    val regulars = fn.parameters.filter { it.kind == IrParameterKind.Regular }
    val requiredCount = regulars.indexOfLast { !isDefaultedSourceParam(it) } + 1
    if (requiredCount < regulars.size && arraySizeGetter == null) return@runCatching null
    for (i in requiredCount until regulars.size) {
      if (!isDefaultedSourceParam(regulars[i])) return@runCatching null
    }
    val receiverCount = fn.parameters.count {
      it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.ExtensionReceiver
    }
    ResolvedFactory(idString.hashCode(), idString, fn, requiredCount, receiverCount)
  }.getOrNull()

  /**
   * The one overload of [spec] the fill can call, matched exactly on arity and parameter classFqNames: a
   * top-level non-inline `Modifier` extension in [CuratedFactorySpec.pkg], or with
   * [CuratedFactorySpec.memberOfFq] a non-inline member of that class (with an extension receiver only for
   * a [CuratedFactorySpec.memberExtensionFq] entry). Parameters beyond [CuratedFactorySpec.requiredCount]
   * must be verifiably defaulted, because the ladder branches omit them; otherwise the entry is skipped.
   */
  private fun resolveCuratedFactoryTarget(spec: CuratedFactorySpec): IrSimpleFunction? {
    val candidates = if (spec.memberOfFq != null) {
      pluginContext.referenceClass(ClassId.topLevel(FqName(spec.memberOfFq)))
        ?.owner?.functions?.filter { it.name.asString() == spec.name }?.toList().orEmpty()
    } else {
      pluginContext.referenceFunctions(CallableId(FqName(spec.pkg), Name.identifier(spec.name)))
        .map { it.owner }
    }
    val fn = candidates.singleOrNull { fn ->
      val receiverOk = if (spec.memberOfFq != null) {
        val extOk = if (spec.memberExtensionFq == null) {
          fn.parameters.none { it.kind == IrParameterKind.ExtensionReceiver }
        } else {
          // A scope-member extension (`RowScope`'s `Modifier.weight`): exactly one extension receiver of
          // the spec'd type besides the dispatch receiver.
          val ext = fn.parameters.filter { it.kind == IrParameterKind.ExtensionReceiver }
          ext.size == 1 && ext.first().type.classFqName?.asString() == spec.memberExtensionFq
        }
        fn.parameters.count { it.kind == IrParameterKind.DispatchReceiver } == 1 &&
          fn.parameters.none { it.kind == IrParameterKind.Context } && extOk
      } else {
        val ext = fn.parameters.filter { it.kind == IrParameterKind.ExtensionReceiver }
        fn.parameters.none { it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.Context } &&
          ext.size == 1 && ext.first().type.classFqName?.asString() == MODIFIER_FQN
      }
      !fn.isInline && receiverOk &&
        fn.parameters.filter { it.kind == IrParameterKind.Regular }
          .map { it.type.classFqName?.asString() } == spec.declaredParamFqs
    } ?: return null
    val regulars = fn.parameters.filter { it.kind == IrParameterKind.Regular }
    if (spec.requiredCount < regulars.size && arraySizeGetter == null) return null // no ladder discriminator
    for (i in spec.requiredCount until regulars.size) {
      if (!isDefaultedSourceParam(regulars[i])) return null // an omittable param must carry a real default
    }
    return fn
  }

  /** The `Modifier` companion object (target of the zero-argument `{ _ -> Modifier }` accessor), or null. */
  private fun resolveModifierCompanion(): IrClassSymbol? {
    val companion = runCatching {
      pluginContext.referenceClass(ClassId.topLevel(FqName(MODIFIER_FQN)))?.owner?.companionObject()?.symbol
    }.getOrNull()
    if (companion == null) {
      trace("`$MODIFIER_FQN.Companion` did not resolve on this classpath — companion accessor skipped.")
    }
    return companion
  }

  /**
   * The (id, constructor) entry for an admissible real constructor call, or null. Mirrors the producer's
   * `ctorCallOps` admission: a non-generic class with a visible chain, only regular parameters, and no
   * vararg or `@Composable`-typed parameter. There is no stability requirement, because the compiled body
   * runs the same constructor at the same point. The id is `"<classFq>.<init>(<tokens>)"`; `<` cannot
   * appear in identifiers, so this id space is disjoint from every function contract.
   */
  private fun autoCtorEntry(expression: IrConstructorCall): Pair<String, IrConstructor>? = runCatching {
    val ctor = expression.symbol.owner
    val cls = ctor.parent as? IrClass ?: return@runCatching null
    if (cls.typeParameters.isNotEmpty() || ctor.typeParameters.isNotEmpty()) return@runCatching null
    if (cls.kind != ClassKind.CLASS) return@runCatching null
    if (!isAutoVisible(cls)) return@runCatching null
    if (!isAutoVisible(ctor.visibility)) return@runCatching null
    // No stability requirement, mirroring the producer: the compiled body runs the same constructor.
    val params = ctor.parameters.filter { it.kind == IrParameterKind.Regular }
    if (ctor.parameters.size != params.size) return@runCatching null
    if (params.any { it.varargElementType != null }) return@runCatching null
    if (params.any { p ->
        p.type.classFqName?.asString()?.startsWith(COMPOSABLE_FUNCTION_FQN_PREFIX) == true || isContentLambdaParam(p)
      }
    ) {
      return@runCatching null
    }
    val fq = cls.fqNameWhenAvailable?.asString() ?: return@runCatching null
    val id = "$fq.<init>(${params.joinToString(",") { bareTpTokenOrFq(it) }})"
    id to ctor
  }.getOrNull()

  /**
   * The (id, tested type) entry for an `is`, `!is` or `as?` test against a registrar-visible class, which
   * the producer encodes as a registered call (`typeOperatorOps`), or null. The id is `"<classFq>.<is>()"`
   * (with `?.` for a nullable type); `<` cannot appear in an identifier, so it is disjoint from function
   * ids. Generic classes are tested star-projected, matching the erased check the frontend allows.
   */
  private fun autoTypeTestEntry(expression: IrTypeOperatorCall): Pair<String, IrType>? = runCatching {
    val op = expression.operator
    if (op != IrTypeOperator.INSTANCEOF && op != IrTypeOperator.NOT_INSTANCEOF && op != IrTypeOperator.SAFE_CAST) {
      return@runCatching null
    }
    val type = expression.typeOperand
    val cls = type.classOrNull?.owner ?: return@runCatching null
    if (!isAutoVisible(cls)) return@runCatching null
    val fq = cls.fqNameWhenAvailable?.asString() ?: return@runCatching null
    val tested = cls.symbol.starProjectedType
    if (type.isMarkedNullable()) "$fq?.<is>()" to tested.makeNullable() else "$fq.<is>()" to tested
  }.getOrNull()

  /** `{ args -> args[0] is T }` as a `(Array<Any?>) -> Any?` function-registry invoker ([autoTypeTestEntry]). */
  private fun buildTypeTestInvokerLambda(registrar: IrSimpleFunction, type: IrType): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      this.type = argsArrayType
    }
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      +irReturn(irIs(arrayGet(argsParam, 0), type))
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(1).typeWith(argsArrayType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * The minimal legal positional prefix of an admitted constructor (the index after its last non-defaulted
   * parameter), as in [resolveAutoFactory]. Without [arraySizeGetter] there is no ladder, and if any
   * omittable parameter is not verifiably defaulted ([isDefaultedSourceParam]) leaving it unset would be
   * illegal; both cases report the declared count, so [emitPrefixLadder] emits the full-arity call only.
   */
  private fun ctorRequiredCount(regulars: List<IrValueParameter>): Int {
    if (arraySizeGetter == null) return regulars.size
    val required = regulars.indexOfLast { !isDefaultedSourceParam(it) } + 1
    for (i in required until regulars.size) {
      if (!isDefaultedSourceParam(regulars[i])) return regulars.size
    }
    return required
  }

  /**
   * `{ args -> Ctor(args[0] as T0, …) }` as a function-registry invoker, built on [emitPrefixLadder]. The
   * op-13 runtime passes exactly `argCount` elements, so a full-arity invoker would index past the end for
   * a call omitting a defaulted argument (`TextStyle(fontSize = …)`). The producer currently refuses omitted
   * constructor arguments (`OpStreamProducer.ctorCallOps`), so only the full-arity tail runs today; the
   * ladder is in place before the emission that needs it. Every prefix shares the id
   * `"<classFq>.<init>(<all declared tokens>)"`.
   */
  private fun buildCtorInvokerLambda(
    registrar: IrSimpleFunction,
    ctor: IrConstructor,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val cls = ctor.parent as IrClass
    val regulars = ctor.parameters.filter { it.kind == IrParameterKind.Regular }
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      // The constructor call for one prefix length k and one omitted-slot subset. A constructor admitted
      // by [autoCtorEntry] is non-generic with regular parameters only, so there is no receiver slot
      // (`argBase` 0) and nothing to erase; the cast target is the declared parameter type.
      fun callForPrefix(k: Int, omitted: Set<Int>): IrExpression {
        val call = IrConstructorCallImpl.fromSymbolOwner(
          SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, cls.defaultType, ctor.symbol,
        )
        var regularIdx = 0
        for ((i, p) in ctor.parameters.withIndex()) {
          if (p.kind != IrParameterKind.Regular) continue
          if (regularIdx < k && regularIdx !in omitted) {
            call.arguments[i] = irAs(arrayGet(argsParam, regularIdx), p.type)
          }
          regularIdx++
        }
        return call
      }
      emitPrefixLadder(argsParam, argBase = 0, regulars, ctorRequiredCount(regulars), ::callForPrefix)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(1).typeWith(argsArrayType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * The per-enum saver bundle `(Array<Any?>) -> Any?` = `{ hotswanEnumStateSaver(E.values()) }`:
   * everything is bound at compile time (the enum's synthetic `values()` and the hotswan-ios saver
   * function resolved from the classpath), and the arguments are ignored. Null when either symbol is
   * unresolvable; the caller then skips the registration, since an older or absent hotswan-ios must never
   * break the compile.
   */
  private fun buildEnumSaverBundleLambda(
    registrar: IrSimpleFunction,
    enum: IrClass,
  ): IrFunctionExpression? {
    val saverFn = pluginContext.referenceFunctions(
      CallableId(FqName(HOTSWAN_IOS_PKG), Name.identifier("hotswanEnumStateSaver")),
    ).firstOrNull() ?: return null
    val valuesFn = enum.declarations.filterIsInstance<IrSimpleFunction>()
      .firstOrNull { it.name.asString() == "values" && it.parameters.isEmpty() }
      ?: enum.declarations.filterIsInstance<IrSimpleFunction>()
        .firstOrNull { it.name.asString() == "values" }
      ?: return null
    val anyNType = pluginContext.irBuiltIns.anyNType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val valuesCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, valuesFn.symbol)
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, saverFn)
      if (call.typeArguments.size == 1) call.typeArguments[0] = enum.defaultType
      call.arguments[0] = valuesCall
      call.type = anyNType
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(1).typeWith(argsArrayType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * Domain-type admission: [cls] if it is a `@Serializable` class declared in this module whose
   * `KSerializer` a generated registrar can name, else null. It must be `@Serializable` (otherwise there is
   * no `serializer()`), non-generic (a generic accessor needs type-argument serializers, and the runtime
   * refuses such types on save anyway), not `expect` (the platform fragment registers the `actual`),
   * [isAutoVisible] (a private link makes the klib signature file-local and the reference would become a
   * throwing `IrLinkageError`), and have a zero-argument companion `serializer()` ([serializerAccessorOf];
   * without the serialization plugin there is simply no registration).
   */
  private fun serializableDomainTypeOf(cls: IrClass): IrClass? {
    if (registerDomainTypeFn == null) return null
    if (cls.annotationsCompat.none { it.type.classFqName == SERIALIZABLE_FQN }) return null
    if (cls.typeParameters.isNotEmpty()) return null
    if (cls.isExpect) return null
    if (!isAutoVisible(cls)) return null
    if (serializerAccessorOf(cls) == null) return null
    return cls
  }

  /**
   * The `(companion, serializer())` pair backing `X.serializer()`, or null when [cls] has no such accessor.
   *
   * Mirrors `RememberSaveablePromoter.buildSerializerCall` (companion object, then a `serializer` function
   * with no type parameters and no regular parameters). The two must agree on which types are
   * serializer-resolvable at IR time, because the promoter lowers such a value into the save form this
   * registrar teaches the next image to restore.
   */
  private fun serializerAccessorOf(cls: IrClass): Pair<IrClass, IrSimpleFunction>? {
    val companion = cls.companionObject() ?: return null
    val accessor = companion.declarations
      .asSequence()
      .filterIsInstance<IrSimpleFunction>()
      .firstOrNull { fn ->
        fn.name.asString() == SERIALIZER_ACCESSOR_NAME &&
          fn.typeParameters.isEmpty() &&
          fn.parameters.none { it.kind == IrParameterKind.Regular }
      } ?: return null
    return companion to accessor
  }

  /**
   * Reports, once per clashing id, that two `@Serializable` types in this module claim the same wire id.
   *
   * The runtime's rule is first registration wins, reported at startup, because a silent overwrite would
   * restore a value as the wrong type into the user's `Saver.restore`. The emitted order is sorted by
   * fqName, so the winner is stable; this warning is the build-time half, naming the types and the remedy.
   */
  private fun reportDomainTypeSerialNameClashes(domainTypes: List<IrClass>) {
    if (domainTypes.size < 2) return
    domainTypes.groupBy { domainTypeSerialName(it) }
      .filterValues { it.size > 1 }
      .forEach { (serialName, clashing) ->
        val names = clashing.mapNotNull { it.fqNameWhenAvailable?.asString() }
        warn(
          "two or more @Serializable types claim the serial name '$serialName' ($names) — across a hot " +
            "reload only the FIRST is restorable and the others' saved state falls back to `init()`. Give " +
            "one of them a distinct @SerialName.",
        )
      }
  }

  /**
   * The wire id [cls] is registered under: its `@SerialName("…")` when present, else its fully qualified
   * name (kotlinx-serialization's `descriptor.serialName` default). Only used for the build-time collision
   * report; the emitted call carries no id, and the runtime reads it from the serializer's descriptor.
   */
  private fun domainTypeSerialName(cls: IrClass): String {
    val explicit = cls.annotationsCompat
      .firstOrNull { it.type.classFqName == SERIALIZABLE_SERIAL_NAME_FQN }
      ?.arguments?.firstNotNullOfOrNull { (it as? IrConst)?.value as? String }
    return explicit ?: cls.fqNameWhenAvailable?.asString() ?: cls.name.asString()
  }

  /**
   * `hotSwanRegisterDomainType(<X>.Companion.serializer())`, one line per `@Serializable` domain type,
   * teaching this image's decode table how to rebuild `X` from a warm-restart payload.
   *
   * Null when the accessor stopped resolving between admission and emission (defensive; the caller then
   * skips that type rather than emitting a half-built call).
   */
  private fun IrBuilderWithScope.buildDomainTypeRegisterCall(cls: IrClass): IrExpression? {
    val registerFn = registerDomainTypeFn ?: return null
    val (companion, accessor) = serializerAccessorOf(cls) ?: return null
    // `X.Companion.serializer()` is a member of the companion object, so that object is its dispatch receiver.
    val serializerCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, accessor.symbol).apply {
      type = accessor.returnType
      for ((i, p) in accessor.parameters.withIndex()) {
        if (p.kind == IrParameterKind.DispatchReceiver) arguments[i] = irGetObject(companion.symbol)
      }
    }
    val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, registerFn)
    // `fun <T : Any> hotSwanRegisterDomainType(serializer: KSerializer<T>)`: bind T to the domain class so
    // the call is not left with an unsubstituted type parameter (the [buildEnumSaverBundleLambda] idiom).
    if (call.typeArguments.size == 1) call.typeArguments[0] = cls.defaultType
    for ((i, p) in registerFn.owner.parameters.withIndex()) {
      if (p.kind == IrParameterKind.Regular) call.arguments[i] = serializerCall
    }
    return call
  }

  /**
   * The positional-prefix and sentinel-mask ladder shared by the op-13 function and constructor invokers
   * ([buildFactoryInvokerLambda], [buildCtorInvokerLambda]), which follow one producer contract: a short
   * `argCount` runs the callee's own defaults for the remaining parameters. [callForPrefix] builds the call
   * for prefix length k with the [omitted] slots unset (how FIR2IR represents an omitted defaulted
   * argument, routed through the callee's `$default` bridge by the backend).
   *
   * There is one `args.size == argBase + k` branch per legal k from [requiredCount], and the full-arity
   * call is the unconditional tail, so a non-contract `argCount` fails loudly. When the callee has at most
   * [MAX_SENTINEL_MASKABLE_DEFAULTED] defaulted parameters and the sentinel resolves, each branch also
   * tests the defaulted slots before its last argument for `HotSwanDefaultOmitted` and leaves those unset,
   * mirroring the producer's mid-omission rule. [requiredCount] must equal `regulars.size` when
   * [arraySizeGetter] is null.
   */
  private fun IrBlockBodyBuilder.emitPrefixLadder(
    argsParam: IrValueParameter,
    argBase: Int,
    regulars: List<IrValueParameter>,
    requiredCount: Int,
    callForPrefix: (Int, Set<Int>) -> IrExpression,
  ) {
    val declared = regulars.size
    val defaultedCount = regulars.count { isDefaultedSourceParam(it) }
    val maskCapable = defaultOmittedObject != null && defaultedCount in 1..MAX_SENTINEL_MASKABLE_DEFAULTED
    fun branchStatement(k: Int): IrExpression {
      val maskable =
        if (maskCapable) {
          (0 until (k - 1).coerceAtLeast(0)).filter { isDefaultedSourceParam(regulars[it]) }
        } else {
          emptyList()
        }
      fun tree(remaining: List<Int>, omitted: Set<Int>): IrExpression =
        if (remaining.isEmpty()) {
          irReturn(callForPrefix(k, omitted))
        } else {
          irIfThenElse(
            pluginContext.irBuiltIns.unitType,
            irSentinelCheck(argsParam, argBase + remaining[0]),
            tree(remaining.drop(1), omitted + remaining[0]),
            tree(remaining.drop(1), omitted),
          )
        }
      return tree(maskable, emptySet())
    }
    for (k in requiredCount until declared) {
      +irIfThen(
        pluginContext.irBuiltIns.unitType,
        irEquals(arraySize(argsParam), irInt(argBase + k)),
        branchStatement(k),
      )
    }
    +branchStatement(declared)
  }

  /**
   * The stored factory invoker, e.g. `{ args -> (args[0] as Modifier).padding(args[1] as Dp) }`, a
   * `Function1<Array<Any?>, Any?>`: receivers from the leading `args` slots and each supplied user argument
   * after them (boxed value-class arguments such as `Dp` or `Color` coerce back on the cast). The
   * producer's positional-prefix contract, where a short `argCount` means the callee's own defaults run
   * for the remaining parameters, is served by [emitPrefixLadder].
   */
  private fun buildFactoryInvokerLambda(
    registrar: IrSimpleFunction,
    factory: ResolvedFactory,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    // A receiverless auto factory (`tween`) has no receiver slot, so user arguments start at `args[0]`. A
    // scope-member extension has two receivers (dispatch `args[0]`, extension `args[1]`), so they start
    // at `args[2]`, matching the producer's `registeredCallOps` push layout.
    val argBase = factory.receiverCount
    val regulars = factory.fn.parameters.filter { it.kind == IrParameterKind.Regular }
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      // The call for one prefix length k and one omitted-slot subset: `Fn([args[0] as R,] args[base] as
      // T0 …)`, with every declared parameter at or beyond k, and every parameter in [omitted], left
      // unset (defaulted, verified at resolution; the backend's default-argument lowering runs them).
      fun callForPrefix(k: Int, omitted: Set<Int>): IrExpression {
        val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, factory.fn.symbol)
        // Type arguments and every cast target come from one erasure, so they cannot disagree; a bare
        // type-parameter parameter erases to `Any?` when its bound gives nothing better.
        val slot = eraseTypeArguments(call, factory.fn)
        var regularIdx = 0
        for ((i, p) in factory.fn.parameters.withIndex()) {
          when (p.kind) {
            // Dispatch = `args[0]`; extension = the last receiver slot (`args[receiverCount - 1]`), which
            // is `args[0]` for a single-receiver factory and `args[1]` for a member extension after the
            // dispatch scope.
            IrParameterKind.DispatchReceiver ->
              call.arguments[i] = irAs(arrayGet(argsParam, 0), slot(p.type))
            IrParameterKind.ExtensionReceiver ->
              call.arguments[i] = irAs(arrayGet(argsParam, factory.receiverCount - 1), slot(p.type))
            IrParameterKind.Regular -> {
              if (regularIdx < k && regularIdx !in omitted) {
                call.arguments[i] = irAs(arrayGet(argsParam, argBase + regularIdx), slot(p.type))
              }
              regularIdx++
            }
            else -> {} // context receivers never pass resolution/admission
          }
        }
        // A return naming the callee's or its class's type parameters is typed by the erasure, the value the compiled
        // generic call produces; a free class parameter (`Map.get`'s `V?`) must not reach the registrar's file.
        call.type = if (factory.fn.typeParameters.isNotEmpty()) anyNType else slot(call.type)
        return call
      }
      emitPrefixLadder(argsParam, argBase, regulars, factory.requiredCount, ::callForPrefix)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(1).typeWith(argsArrayType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * `{ _ -> <object instance> }`, the zero-argument object accessor (the `Modifier` companion under
   * [MODIFIER_COMPANION_ID_STRING], and every collected `object` or companion push under `"<fq>()"`).
   */
  private fun buildObjectInvokerLambda(
    registrar: IrSimpleFunction,
    objectClass: IrClassSymbol,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    } // unused (zero-arg accessor)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      +irReturn(irGetObject(objectClass))
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(1).typeWith(argsArrayType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * `{ _ -> (Owner.)<val> }`, the zero-argument singleton-`val` reader: the getter called on its owning
   * object (an `object` or companion member) or without a receiver (a top-level `val`). The read runs live
   * on every interpretation, like the compiled read.
   */
  private fun buildSingletonValInvokerLambda(
    registrar: IrSimpleFunction,
    entry: AutoSingletonVal,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    } // unused (zero-arg read)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val getter = entry.property.getter!!
      val getterCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, getter.symbol)
      for ((i, p) in getter.parameters.withIndex()) {
        when {
          p.kind == IrParameterKind.DispatchReceiver && entry.ownerObject != null ->
            getterCall.arguments[i] = irGetObject(entry.ownerObject)
          // A `Res.string.foo` accessor: the extension receiver is the generated `Res.string` object.
          p.kind == IrParameterKind.ExtensionReceiver && entry.extensionReceiverObject != null ->
            getterCall.arguments[i] = irGetObject(entry.extensionReceiverObject)
        }
      }
      if (getterCall.type.classifierOrNull is IrTypeParameterSymbol) getterCall.type = anyNType
      +irReturn(getterCall)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(1).typeWith(argsArrayType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /** `{ _ -> EnumClass.ENTRY }`, the zero-argument enum-entry reader. */
  private fun buildEnumEntryInvokerLambda(
    registrar: IrSimpleFunction,
    entry: AutoEnumEntry,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    } // unused (zero-arg read)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      +irReturn(IrGetEnumValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, entry.enumType, entry.entry))
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(1).typeWith(argsArrayType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  // ── OP_MAKE_LAMBDA: baseline-lambda registration (non-composable lambda literals) ────────────────────

  /**
   * The body fingerprint of an eligible non-composable lambda literal, or null. Eligibility mirrors the
   * producer's `makeLambdaOps` (a divergence only leaves an id unregistered): a non-composable function
   * type (content lambdas belong to ops 6 and 18), `suspend` allowed (the hoisted copy is compiled code),
   * and at most [MAX_LAMBDA_CAPTURES] captures. The fingerprint covers the lambda's source span and
   * [lambdaCaptureSig]; source offsets survive Compose lowering for non-composable lambdas, so this pass and
   * the pre-lowering producer compute the same id.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun lambdaFingerprintOf(
    expr: IrFunctionExpression,
    sourceTextByFile: MutableMap<String, String?>,
  ): String? {
    val fn = expr.function
    // A `@Composable` content lambda is `Function{N+2}` carrying a `Composer` type argument (or the type
    // annotation) and goes through ops 6/18, never op 19. Same discriminator as `isContentLambdaParam`,
    // applied to the expression type.
    if (isComposableFunctionExpression(expr)) return null
    val captures = LambdaCaptures.of(fn) ?: return null
    if (captures.size > MAX_LAMBDA_CAPTURES) return null
    // Hoist safety is enforced at registration by [rebuiltBodyIsClosed] / [rebuiltBodyIsLinkable], which
    // inspect the actual relocated, capture-rebound body and drop any lambda that is not self-contained.
    // The failure is a property of the copied tree, not the source, and a dropped registration is only a
    // stream rejected at install, never a wrong call.
    val span = lambdaSourceSpanText(expr, sourceTextByFile) ?: return null
    return hotswanLambdaFingerprint(span, lambdaCaptureSig(captures))
  }

  /**
   * The shared lambda-fingerprint formula, identical to the producer's `hotswanLambdaFingerprint`; both
   * halves derive this one-liner and their agreement is the soundness contract. [span] is
   * `"<filePath>|<unique span text>"` (see [lambdaSourceSpanText]); [captureSig] is `""` without captures
   * and otherwise the signature from [lambdaCaptureSig]. An unchanged lambda yields the same string, and
   * so the same id, on both sides; any edit to the lambda's characters or captures moves the id and the
   * reload is rejected (baseline kept).
   */
  private fun hotswanLambdaFingerprint(span: String, captureSig: String): String =
    "$HOTSWAN_LAMBDA_FP_PREFIX$span|$captureSig"

  /**
   * The lambda's span key `"<filePath>|<uniqueSpanText>"`, or null when no usable span exists: the
   * lambda's source text, widened leftwards until it is unique in the file ([uniqueSpanText]).
   *
   * The key carries no source position. With the absolute offset in it, any edit earlier in the file would
   * re-key every lambda below and reject the whole enclosing composable's stream. A unique text window
   * keeps an untouched lambda's id stable while an edited lambda still changes its own id (the interpreter
   * must never run edited code). A rank among identical spans is not stable across builds and could
   * cross-wire reordered lambdas; an enclosing-declaration component is not a shared input, since Compose's
   * `ComposableSingletons` extraction and the adapter shell re-parent lambdas the producer sees in place.
   *
   * Limits: for a lambda whose text is duplicated in its file, an edit just before it re-keys it (a
   * refusal); and an edit that removes a lambda and adds an identical-looking one whose window matches
   * makes the newcomer inherit the old id.
   */
  private fun lambdaSourceSpanText(
    expr: IrFunctionExpression,
    sourceTextByFile: MutableMap<String, String?>,
  ): String? {
    val filePath = runCatching { expr.function.fileOrNull?.fileEntry?.name }.getOrNull() ?: return null
    val start = expr.startOffset
    val end = expr.endOffset
    // Synthetic or degenerate offsets cannot be fingerprinted. `end == start` is refused too: an empty
    // span is not a lambda body and can never be unique.
    if (start < 0 || end <= start) return null
    val text = sourceTextByFile.getOrPut(filePath) { runCatching { File(filePath).readText() }.getOrNull() }
      ?: return null
    if (end > text.length) return null
    val span = uniqueSpanText(text, start, end) ?: return null
    return "$filePath|$span"
  }

  /**
   * The lambda's `[start, end)` text, extended leftwards by the smallest step of `0, 1, 2, 4, …,
   * MAX_SPAN_LEFT_EXTENSION` (clamped at the file start) that makes it occur exactly once in [text], or
   * null when even the widest window is ambiguous. A unique substring names one position, so two lambdas
   * can never share a key; that matters because identical text does not imply an equivalent compiled body
   * (`{ b.tap() }` over `Box<Int>` and `Box<String>` sign the same captures). Most lambdas extend by 0.
   * Identical to the producer's `uniqueSpanText`; doubling keeps the scan cheap and the result a pure
   * function of the shared inputs.
   */
  private fun uniqueSpanText(text: String, start: Int, end: Int): String? {
    var k = 0
    while (true) {
      val from = start - k
      val candidate = text.substring(from, end)
      if (spanTextIsUniqueInFile(text, candidate)) return candidate
      if (from == 0 || k >= MAX_SPAN_LEFT_EXTENSION) return null
      k = if (k == 0) 1 else k * 2
      if (start - k < 0) k = start
    }
  }

  /**
   * `true` if [spanText] occurs exactly once in [text], counted textually (comments and strings included),
   * like the producer's. Over-counting only widens the window. Compose's same-span memoization wrapper adds
   * no occurrence, since it shares the wrapped lambda's offsets.
   */
  private fun spanTextIsUniqueInFile(text: String, spanText: String): Boolean {
    val first = text.indexOf(spanText)
    return first >= 0 && text.indexOf(spanText, first + 1) < 0
  }

  /**
   * `true` if [expr] is a `@Composable` function-typed lambda: a `Composer` among its FunctionN type
   * arguments (the discriminator [isContentLambdaParam] applies to a parameter type). Those are content
   * lambdas served by ops 6/18; op 19 handles only non-composable ones.
   */
  private fun isComposableFunctionExpression(expr: IrFunctionExpression): Boolean {
    val fq = expr.type.classFqName?.asString() ?: return false
    // K2: the Compose FIR plugin's `ComposableFunction{N}` kind is the marker.
    if (fq.startsWith(COMPOSABLE_FUNCTION_FQN_PREFIX)) return true
    if (!fq.startsWith("kotlin.Function")) return false
    val simple = expr.type as? org.jetbrains.kotlin.ir.types.IrSimpleType ?: return false
    // After lowering, `@Composable () -> Unit` is `Function{N+2}` carrying a `Composer` type argument; an
    // unlowered vantage keeps `Function{N}` with the `@Composable` type annotation. Either is content.
    if (simple.arguments.any {
        (it as? org.jetbrains.kotlin.ir.types.IrTypeProjection)?.type?.classFqName?.asString() == COMPOSER_FQN_STRING
      }
    ) {
      return true
    }
    return expr.type.annotations.any { it.type.classFqName == COMPOSABLE_FQN }
  }

  /**
   * The capture signature, identical to the producer's `lambdaCaptureSig`: `name:typeFqn` per free
   * variable, comma-joined in capture order (`""` without captures). An order or shape disagreement then
   * moves the id and fails safe; the name matters because `(Int, Int)` captures would otherwise match when
   * permuted.
   *
   * This pass runs after [ReloadableAdapterInjector], which turns a reloadable composable's body into a
   * shell with erased parameters `a1..aN: Any?`. A lambda capturing an enclosing parameter would sign it as
   * `a3:kotlin.Any` here but `toggle:kotlin.Function2` in the producer, so shell slots are rendered as the
   * source parameter they stand for (`aK` is block parameter `K - 1` of `hotswanBlockParams()`).
   */
  private fun lambdaCaptureSig(captures: List<IrValueDeclaration>): String =
    captures.joinToString(",") { c ->
      val src = adapterShellSourceParam(c)
      if (src != null) deErasedCaptureSlots++
      val rendered = src ?: c
      "${rendered.name.asString()}:${rendered.type.classFqName?.asString() ?: "?"}"
    }

  /**
   * The source parameter [v] stands for when it is a [ReloadableAdapterInjector] shell slot, else null.
   * Shape-exact rather than name-based (a user lambda may declare its own `a1`): the enclosing function
   * must match the adapter's shell exactly (see [adapterShellSourceParams]); anything less renders [v] as
   * itself, which only costs that lambda's registration.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun adapterShellSourceParam(v: IrValueDeclaration): IrValueDeclaration? {
    val slot = v as? IrValueParameter ?: return null
    if (slot.kind != IrParameterKind.Regular) return null
    val idx = adapterShellSlotIndex(slot.name.asString()) ?: return null
    val shell = slot.parent as? IrSimpleFunction ?: return null
    if (shell.origin != IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA) return null
    val enclosing = shell.parent as? IrSimpleFunction ?: return null
    val sourceParams = adapterShellSourceParams(shell, enclosing) ?: return null
    return sourceParams.getOrNull(idx)
  }

  /**
   * `a1` -> 0, `a2` -> 1, …, the [ReloadableAdapterInjector] shell-slot naming, or null for any other name
   * (including `a0`, `a01` and `a` alone, which the adapter never emits).
   */
  private fun adapterShellSlotIndex(name: String): Int? {
    if (name.length < 2 || name[0] != 'a') return null
    val n = name.substring(1).toIntOrNull() ?: return null
    return if (n >= 1 && name.substring(1) == n.toString()) n - 1 else null
  }

  /**
   * [enclosing]'s source value parameters if [shell] is exactly the baseline `ComposableLambda` shell
   * [ReloadableAdapterInjector] builds for it (`a1..aN: Any?`, `c: Composer`, `changed: Int`, optional
   * `changed1: Int`), with `N` matching [enclosing]'s own source value-parameter count. Null otherwise.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun adapterShellSourceParams(
    shell: IrSimpleFunction,
    enclosing: IrSimpleFunction,
  ): List<IrValueParameter>? {
    val params = shell.parameters
    if (params.any { it.kind != IrParameterKind.Regular }) return null
    // Trailing envelope: `c: Composer`, `changed: Int`, and (arity > 9) `changed1: Int`.
    var tail = params.size
    if (tail >= 1 && params[tail - 1].name.asString() == ADAPTER_SHELL_CHANGED1_NAME) tail--
    if (tail < 2) return null
    if (params[tail - 1].name.asString() != ADAPTER_SHELL_CHANGED_NAME) return null
    if (params[tail - 2].name.asString() != ADAPTER_SHELL_COMPOSER_NAME) return null
    if (params[tail - 2].type.classFqName?.asString() != COMPOSER_FQN_STRING) return null
    val slots = params.subList(0, tail - 2)
    val anyN = pluginContext.irBuiltIns.anyNType
    if (slots.withIndex().any { (i, p) -> p.name.asString() != "a${i + 1}" || p.type != anyN }) return null
    // The enclosing declaration must be the Compose-lowered composable this shell was cut from, with the
    // parameter list the adapter numbered over: [hotswanBlockParams] (extension and context receivers, then
    // the source value parameters), not the source parameters alone. The narrower list would map slot `a1`
    // of an extension composable to its first source parameter and sign every capturing lambda in it with
    // the wrong name and type.
    if (enclosing.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return null
    val blockParams = enclosing.hotswanBlockParams()
    return if (blockParams.size == slots.size) blockParams else null
  }

  /**
   * The stored lambda factory `{ args -> <the original lambda, free variables -> args[i]> }`, returning a
   * deep copy of the baseline lambda. Captures are rebound to `(args[i] as T)` in [lambdaCaptures] order,
   * so the result closes over the reload's current values. The code is always the compiled baseline: an
   * edited lambda has a different fingerprint and is rejected. The original lambda is left untouched.
   */
  private fun buildLambdaFactoryInvokerLambda(
    registrar: IrSimpleFunction,
    lambda: IrFunctionExpression,
    homeFile: IrFile? = null,
  ): IrFunctionExpression? {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    // Re-derive the captures here rather than carrying them from collection, so the rebind is computed off
    // the expression being copied, the same tree `rebuiltBodyIsClosed` then re-verifies.
    val captures = LambdaCaptures.of(lambda.function) ?: return null
    val rebuilt = rebuiltLambda(lambda, lambdaFn, captures, argsParam, homeFile)
      ?: return null // non-self-contained / non-linkable after hoist → skip
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      +irReturn(rebuilt)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(1).typeWith(argsArrayType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * A fresh `IrFunctionExpression` reproducing [lambda] inside [parent]: a new local function whose body
   * is a deep copy of the original, built like [ReloadableAdapterInjector]'s baseline bodies. Rebuilding
   * keeps the types under control: a hoisted Unit lambda can carry a `Unit?` return that fails JVM codegen,
   * so the return is normalized. Each captured read becomes `(args[i] as T)` off [argsParam];
   * [rebuiltBodyIsClosed] and [rebuiltBodyIsLinkable] then verify the final tree, so a missed capture or an
   * unlinkable reference drops the lambda instead of emitting a broken symbol.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun rebuiltLambda(
    lambda: IrFunctionExpression,
    parent: IrDeclarationParent,
    captures: List<IrValueDeclaration>,
    argsParam: IrValueParameter,
    homeFile: IrFile? = null,
  ): IrFunctionExpression? {
    val src = lambda.function
    val captureIndex = HashMap<IrValueSymbol, Int>()
    captures.forEachIndexed { i, c -> captureIndex[c.symbol] = i }
    // A lambda whose value is discarded (statement position) can carry a return type that fails once
    // hoisted (`Unit?`, or `Any?` expected from the discarding position). A `Unit` or `Any` return is
    // normalized to the non-null `unitType`; a value-returning lambda (`() -> Int`) keeps its type.
    fun normalize(t: IrType): IrType {
      val fq = t.classFqName?.asString()
      if (fq == "kotlin.Unit" || fq == "kotlin.Any") return pluginContext.irBuiltIns.unitType
      return t
    }
    val retType = normalize(src.returnType)
    val newFn = pluginContext.irFactory.buildFun {
      startOffset = SYNTHETIC_OFFSET
      endOffset = SYNTHETIC_OFFSET
      name = Name.special("<anonymous>")
      visibility = DescriptorVisibilities.LOCAL
      returnType = retType
      origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
      isSuspend = src.isSuspend
    }.also { it.parent = parent }
    // Re-create the value parameters. A receiver-scoped lambda (`Modifier.drawBehind { }`) carries its
    // receiver as an `ExtensionReceiver`; it is re-created as a leading regular parameter, which is how an
    // extension function type is represented (`Recv.() -> R` is `Function1<Recv, R>`), so reads of it are
    // rebound and the arity stays right. The producer treats every parameter kind as owned, so skipping it
    // would drop a lambda the producer still emits. Dispatch and context parameters never occur here.
    val paramMap = HashMap<IrValueSymbol, IrValueParameter>()
    for (p in src.parameters) {
      if (p.kind != IrParameterKind.Regular && p.kind != IrParameterKind.ExtensionReceiver) continue
      // An extension receiver is named `<this>`, a special name that is not a legal parameter identifier,
      // so the re-created slot gets a synthetic identifier.
      val slotName = if (p.kind == IrParameterKind.ExtensionReceiver) RECEIVER_SLOT_NAME else p.name
      val np = newFn.addValueParameter {
        name = slotName
        type = p.type
      }
      paramMap[p.symbol] = np
    }
    // Deep-copy the body into the new function (fresh symbols, parent = newFn). `deepCopyWithSymbols` keeps
    // external references and the original source offsets, so three fix-ups are needed once the body is
    // hoisted into the synthetic registrar file, whose `IrFile` has no line table for those offsets (the
    // JVM `LineNumberMapper` would assert): (a) retarget an `IrReturn` from `src` to `newFn`, (b) rebind
    // reads of re-created parameters, and (c) reset every node's offsets to `SYNTHETIC_OFFSET`.
    val bodyCopy = src.body?.deepCopyWithSymbols(newFn)
    // Builds `(args[i] as T)` for capture rebinding, scoped to the rebuilt function whose body holds the
    // reads; neither `irAs` nor `arrayGet` introduces a scope-owned temporary.
    val captureBuilder = DeclarationIrBuilder(pluginContext, newFn.symbol)
    if (bodyCopy != null) {
      // (a) and (b): retarget returns and re-created parameter reads, and rebind each captured free
      // variable to the factory's `args[i]`.
      bodyCopy.transform(
        object : org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid() {
          override fun visitGetValue(expression: IrGetValue): org.jetbrains.kotlin.ir.expressions.IrExpression {
            paramMap[expression.symbol]?.let {
              return IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, it.type, it.symbol)
            }
            // `deepCopyWithSymbols` keeps a captured read pointing at the original enclosing declaration,
            // which is exactly the key [captureIndex] holds.
            captureIndex[expression.symbol]?.let { i ->
              return captureBuilder.irAs(captureBuilder.arrayGet(argsParam, i), expression.type)
            }
            return super.visitGetValue(expression)
          }

          // Rebind delegated-local accessor calls to `State.value` on the captured delegate: `<get-x>()`
          // becomes `(args[i] as State<*>).value` (cast back to the read's type) and `<set-x>(v)` becomes
          // `(args[i] as MutableState<Any?>).value = v`. Both targets are public, non-inline interface
          // accessors and so always linkable, which is why the capture analyses admit these accessors (see
          // [delegatedAccessorDelegate]).
          override fun visitCall(
            expression: IrCall,
          ): org.jetbrains.kotlin.ir.expressions.IrExpression {
            val hit = LambdaCaptures.delegatedAccessorDelegate(expression.symbol.owner)
            if (hit != null) {
              val (delegateVar, isSetter) = hit
              val idx = captureIndex[delegateVar.symbol]
              if (idx != null) {
                expression.transformChildrenVoid() // the setter's value arg may hold capture reads
                val stateProp = stateValueProperty(mutable = isSetter)
                  ?: return super.visitCall(expression) // no classpath State → leave; the closed-check drops
                val capRead = captureBuilder.irAs(
                  captureBuilder.arrayGet(argsParam, idx),
                  (stateProp.parent as IrClass).symbol.starProjectedType,
                )
                return if (isSetter) {
                  val setter = stateProp.setter!!
                  IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, setter.symbol).apply {
                    arguments[0] = capRead
                    arguments[1] = expression.arguments[expression.arguments.size - 1]
                    type = pluginContext.irBuiltIns.unitType
                  }
                } else {
                  val getter = stateProp.getter!!
                  val get = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, getter.symbol)
                    .apply {
                      arguments[0] = capRead
                      type = pluginContext.irBuiltIns.anyNType
                    }
                  captureBuilder.irAs(get, expression.type)
                }
              }
            }
            expression.transformChildrenVoid()
            return expression
          }

          override fun visitReturn(
            expression: org.jetbrains.kotlin.ir.expressions.IrReturn,
          ): org.jetbrains.kotlin.ir.expressions.IrExpression {
            expression.transformChildrenVoid()
            return if (expression.returnTargetSymbol == src.symbol) {
              IrReturnImpl(
                expression.startOffset,
                expression.endOffset,
                expression.type,
                newFn.symbol,
                expression.value,
              )
            } else {
              expression
            }
          }
        },
        null,
      )
      // (c) Reset every node's offsets to SYNTHETIC_OFFSET. A visitor reaches every element (a
      // transformer's `visitElement` is bypassed by node-specific dispatch such as `visitGetField`). The
      // original user-file offsets are invalid in the synthetic registrar file and trip the JVM
      // `LineNumberMapper`.
      bodyCopy.acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
          (element as? IrElementBase)?.let {
            it.startOffset = SYNTHETIC_OFFSET
            it.endOffset = SYNTHETIC_OFFSET
          }
          element.acceptChildrenVoid(this)
        }
      })
      (bodyCopy as? IrElementBase)?.let {
        it.startOffset = SYNTHETIC_OFFSET
        it.endOffset = SYNTHETIC_OFFSET
      }
    }
    newFn.body = bodyCopy
    // The rebuilt body must be closed once relocated into the registrar file: no value or field read from
    // outside its own tree and no call to an enclosing local function. A capture `deepCopyWithSymbols` left
    // behind would corrupt the klib at the Kotlin/Native framework link or fail JVM codegen, so such a
    // lambda is dropped (it costs only its op-19 coverage). [argsParam] is the one legitimate outside
    // symbol: every rebind reads through it.
    if (bodyCopy != null && !rebuiltBodyIsClosed(newFn, bodyCopy, argsParam.symbol)) {
      lastHoistDrop = LambdaHoistDrop.UNCLOSED
      return null
    }
    // Closure is necessary but not sufficient: a self-contained body may still reference a private or
    // local declaration of its own file, whose file-local klib signature does not resolve from the
    // registrar's file. Kotlin/Native partial linkage would patch that reference into a
    // `throw IrLinkageError`, so the factory would register and then throw when the interpreter invokes
    // it, with no fallback. Drop those too: an unregistered id is rejected at install and the baseline is
    // kept.
    if (bodyCopy != null && !rebuiltBodyIsLinkable(newFn, bodyCopy, homeFile)) {
      // `rebuiltBodyIsLinkable` records LOCAL_CLASS when that was the cause; otherwise it is a file-local ref.
      if (lastHoistDrop != LambdaHoistDrop.LOCAL_CLASS) lastHoistDrop = LambdaHoistDrop.FILE_LOCAL_REF
      return null
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      // The lambda's own function type (`Function{N}`, or `SuspendFunction{N}` for a suspend lambda),
      // Unit-normalized.
      type = newFn.parameters.count { it.kind == IrParameterKind.Regular }.let { n ->
        if (newFn.isSuspend) pluginContext.irBuiltIns.suspendFunctionN(n) else pluginContext.irBuiltIns.functionN(n)
      }.typeWith(newFn.parameters.filter { it.kind == IrParameterKind.Regular }.map { it.type } + retType),
      function = newFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * `true` if [body] (deep-copied under [rebuiltFn]) only references what travels with it: every
   * [IrGetValue] resolves inside [rebuiltFn]'s tree or to [enclosingArgs] (the factory's `args`, so this
   * also verifies that capture rebinding was complete), there is no [IrGetField], and no [IrCall] targets a
   * function local to a foreign scope.
   *
   * Non-local jumps escape too. A `return@outer` aimed at an enclosing lambda (`derivedStateOf {
   * x?.let { … ?: return@derivedStateOf null } }`, hoisting the inner `let`) still names that enclosing
   * local function, whose file-local klib signature is anchored to its top-level declaration; relocated,
   * the whole module klib fails to load ("Not found Idx for …"). A `break`/`continue` to an enclosing loop
   * (legal in inline lambdas since Kotlin 2.2) is the same escape: the copy keeps pointing at the original
   * loop, and serialization or JVM codegen fails. There is no sound repair, so such lambdas are dropped
   * (see `MakeLambdaRegistrationTest`).
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun rebuiltBodyIsClosed(
    rebuiltFn: IrSimpleFunction,
    body: IrElement,
    enclosingArgs: IrValueSymbol,
  ): Boolean {
    // Value symbols and functions owned by the rebuilt tree (parameters of `rebuiltFn` and of nested
    // functions, plus every variable declared inside); any read outside this set is a surviving capture.
    val ownValues = HashSet<IrValueSymbol>().apply { add(enclosingArgs) }
    val ownFunctions = HashSet<IrSimpleFunction>().apply { add(rebuiltFn) }
    // Every return target the rebuilt tree owns: its own functions plus any `IrReturnableBlock` inside it
    // (an inlined callee's block). A return naming anything else escapes the tree.
    val ownReturnTargets = HashSet<IrReturnTargetSymbol>().apply { add(rebuiltFn.symbol) }
    // Every loop the rebuilt tree owns. `IrBreakContinue` points at its `IrLoop` node, not a symbol, and
    // `deepCopyWithSymbols` keeps a loop outside the copied subtree as is: the same escape as a return
    // target. Identity-keyed, like [ownFunctions] (`IrLoop` does not override equals/hashCode).
    val ownLoops = HashSet<IrLoop>()
    rebuiltFn.parameters.forEach { ownValues.add(it.symbol) }
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrReturnableBlock) ownReturnTargets.add(element.symbol)
        if (element is IrLoop) ownLoops.add(element)
        element.acceptChildrenVoid(this)
      }
      override fun visitVariable(declaration: org.jetbrains.kotlin.ir.declarations.IrVariable) {
        ownValues.add(declaration.symbol)
        declaration.acceptChildrenVoid(this)
      }
      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        ownFunctions.add(declaration)
        ownReturnTargets.add(declaration.symbol)
        declaration.parameters.forEach { ownValues.add(it.symbol) }
        declaration.acceptChildrenVoid(this)
      }
    })
    fun calleeIsForeignLocal(callee: IrSimpleFunction): Boolean {
      var p: IrDeclarationParent? = callee.parent
      var hops = 0
      while (p != null && hops++ < 64) {
        when (p) {
          is IrClass -> return false
          // The nearest enclosing function decides. If the copy owns it, the callee was declared inside
          // the lambda (a local `fun drawEye`); walking past it would reach the registrar's factory function
          // and wrongly drop every lambda that declares a local function.
          is IrSimpleFunction -> return p !in ownFunctions
          is IrFile, is IrPackageFragment -> return false
        }
        p = (p as? org.jetbrains.kotlin.ir.declarations.IrDeclaration)?.parent ?: return true
      }
      return true
    }
    var closed = true
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) { if (closed) element.acceptChildrenVoid(this) }
      override fun visitGetValue(expression: IrGetValue) {
        if (expression.symbol !in ownValues) closed = false
      }
      override fun visitGetField(expression: IrGetField) { closed = false }

      // A `return@outerLambda` still names a function outside the copy, a file-local klib symbol anchored
      // to the original top-level parent (see the KDoc).
      override fun visitReturn(expression: IrReturn) {
        if (expression.returnTargetSymbol !in ownReturnTargets) closed = false
        if (closed) expression.acceptChildrenVoid(this)
      }

      // A `break`/`continue` naming an enclosing loop is the same escape (see the KDoc).
      override fun visitBreakContinue(jump: IrBreakContinue) {
        if (jump.loop !in ownLoops) closed = false
        if (closed) jump.acceptChildrenVoid(this)
      }
      override fun visitCall(expression: IrCall) {
        if (calleeIsForeignLocal(expression.symbol.owner)) closed = false
        if (closed) expression.acceptChildrenVoid(this)
      }
    })
    return closed
  }

  /**
   * `true` if every declaration the rebuilt [body] references still resolves after relocation into the
   * registrar's file; the companion of [rebuiltBodyIsClosed], which covers values.
   *
   * A private, private-to-this or local declaration has a file-local klib `IdSignature`. In
   * `remember { MapHandler }` with a file-private `object MapHandler`, the body is closed but the reference
   * would not link from the registrar's file: Kotlin/Native partial linkage replaces it with a
   * `throw IrLinkageError`, so the factory registers (the stream is accepted) and then throws
   * mid-composition. The same relocation is invalid on the JVM, where a private top-level declaration is
   * package-private.
   *
   * A local class does not travel with the copy either: its signature's parent is its original top-level
   * declaration, so `remember { object : PopupPositionProvider { … } }` relocated makes the module klib
   * fail to deserialize ("Not found Idx …"). A body that declares a class is never hoistable.
   *
   * A reference is linkable if it is declared inside the rebuilt tree (and is not a class), or its parent
   * chain has no private or local link; a top-level private of [homeFile] is allowed when hoisting into
   * that file. Declaration references and every mentioned type are checked. Over-rejection only costs that
   * lambda's op-19 coverage.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun rebuiltBodyIsLinkable(rebuiltFn: IrSimpleFunction, body: IrElement, homeFile: IrFile? = null): Boolean {
    // (a) Everything declared inside the rebuilt tree travels with the deep copy, so a file-local signature
    // on it is harmless. Identity-keyed, as in [rebuiltBodyIsClosed]. A class is the exception: its
    // signature stays anchored to the original top-level parent (see the KDoc), so the whole body bails.
    var declaresClass = false
    val ownDeclarations = HashSet<IrDeclaration>().apply { add(rebuiltFn) }
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrClass) declaresClass = true
        if (element is IrDeclaration) ownDeclarations.add(element)
        element.acceptChildrenVoid(this)
      }
    })
    if (declaresClass) {
      lastHoistDrop = LambdaHoistDrop.LOCAL_CLASS
      return false
    }

    /** (b) Walks [decl]'s parent chain: owned is linkable, a file-local link is not, a file ends the walk. */
    fun linkable(decl: IrDeclaration?): Boolean {
      var node: IrDeclaration? = decl ?: return true
      var hops = 0
      while (node != null && hops++ < 64) {
        if (node in ownDeclarations) return true
        if (node is IrDeclarationWithVisibility && isFileLocalVisibility(node.visibility) && !isHomeFilePrivate(node, homeFile)) {
          return false
        }
        node = node.parent as? IrDeclaration // an IrFile / IrPackageFragment parent ends the walk
      }
      return node == null // ran off the top cleanly; a 64-hop overrun is treated as unlinkable (defensive)
    }

    var ok = true
    fun checkDecl(decl: IrDeclaration?) {
      if (ok && !linkable(decl)) ok = false
    }
    fun checkType(type: IrType?) {
      if (!ok || type == null) return
      // A type parameter is not a class, so `classOrNull` is null and the declaration walk would let it
      // through. A lambda cannot declare type parameters, so one appearing here belongs to an enclosing
      // generic function or class and is left dangling by the hoist (capture rebinding materializes
      // `args[i] as T`, so a capture typed by the enclosing composable's `T` puts that symbol into the
      // registrar's file). Reject it unless its owner travels with the copy.
      (type.classifierOrNull as? IrTypeParameterSymbol)?.let { tp ->
        if (tp.owner !in ownDeclarations) {
          ok = false
          return
        }
      }
      checkDecl(type.classOrNull?.owner)
      (type as? IrSimpleType)?.arguments?.forEach { checkType((it as? IrTypeProjection)?.type) }
    }

    /**
     * A member-access node: its callee's linkability plus the call's own type arguments. [checkType]
     * covers `element.type` and `typeOperand`, but not a call's type-argument list, so `foo<PrivateThing>(x)`
     * would otherwise escape whenever the argument does not also appear in the return type. The deep copy
     * carries those type arguments into the registrar's file, where a file-local classifier among them
     * dangles. Mirrored in `OpStreamProducer.lambdaBodyIsLinkable`.
     */
    fun checkAccess(expression: IrMemberAccessExpression<*>, decl: IrDeclaration?) {
      checkDecl(decl)
      expression.typeArguments.forEach { checkType(it) }
    }

    // The rebuilt function's own signature is serialized into the registrar's file too, copied from the
    // original (`normalize(src.returnType)`, `addValueParameter { type = p.type }`), so a file-local
    // classifier there dangles just the same. The body walk below never reaches it.
    checkType(rebuiltFn.returnType)
    rebuiltFn.parameters.forEach { checkType(it.type) }

    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (!ok) return
        if (element is IrExpression) checkType(element.type)
        element.acceptChildrenVoid(this)
      }
      override fun visitGetObjectValue(expression: IrGetObjectValue) {
        checkDecl(expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitGetEnumValue(expression: IrGetEnumValue) {
        checkDecl(expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitClassReference(expression: IrClassReference) {
        checkDecl(expression.symbol.owner as? IrDeclaration)
        visitElement(expression)
      }
      override fun visitCall(expression: IrCall) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitConstructorCall(expression: IrConstructorCall) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitDelegatingConstructorCall(expression: IrDelegatingConstructorCall) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitEnumConstructorCall(expression: IrEnumConstructorCall) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitFunctionReference(expression: IrFunctionReference) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitPropertyReference(expression: IrPropertyReference) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitFieldAccess(expression: IrFieldAccessExpression) {
        checkDecl(expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitTypeOperator(expression: IrTypeOperatorCall) {
        checkType(expression.typeOperand)
        visitElement(expression)
      }
      override fun visitVariable(declaration: IrVariable) {
        checkType(declaration.type)
        visitElement(declaration)
      }
      override fun visitValueParameter(declaration: IrValueParameter) {
        checkType(declaration.type)
        visitElement(declaration)
      }
      override fun visitFunction(declaration: IrFunction) {
        checkType(declaration.returnType)
        visitElement(declaration)
      }
    })
    return ok
  }

  /**
   * A top-level `private` of [homeFile]: a copy hoisted into a function added to that file resolves it.
   * Only the file's own top level counts: a class-private member stays out of reach of any function outside
   * its class, and a local of another function out of reach of any copy. Mirrored in
   * `OpStreamProducer.lambdaLinkRefusal`.
   */
  private fun isHomeFilePrivate(decl: IrDeclarationWithVisibility, homeFile: IrFile?): Boolean =
    homeFile != null && decl.visibility == DescriptorVisibilities.PRIVATE && (decl as? IrDeclaration)?.parent === homeFile

  /**
   * `true` for visibilities that do not survive a hoist into another file of the same module: Kotlin
   * serializes such a declaration under a file-local `IdSignature` (rendered `…|null[0]`). Public, internal
   * and protected are module-wide symbols and hoist cleanly (the registrar is always in the same module);
   * this is the complement of the public-or-internal bar [isAutoVisible] applies elsewhere.
   */
  private fun isFileLocalVisibility(visibility: DescriptorVisibility): Boolean =
    visibility == DescriptorVisibilities.PRIVATE ||
      visibility == DescriptorVisibilities.PRIVATE_TO_THIS ||
      visibility == DescriptorVisibilities.LOCAL

  /**
   * The curated value-EXIT candidate pool, lowered callees first. A dependency `@Composable` from
   * [org.jetbrains.kotlin.ir.util.IrPluginContext.referenceFunctions] arrives in its unlowered metadata
   * shape, without `$composer`/`$default`, and fails every curated resolver's lowered check. The lowered
   * callees this module's bodies reference ([calledComposables]) are lowered by construction, and their
   * presence proves the module calls the API. The classpath is only the fallback; the two pools are not
   * combined, or `singleOrNull` would see the lowered and unlowered views of one declaration and bail.
   */
  private fun curatedValueExitPool(
    pkg: String,
    name: String,
    loweredCallees: Collection<IrSimpleFunction>,
  ): List<IrSimpleFunction> {
    val fromCallSites = loweredCallees.filter { it.name.asString() == name && exitTargetFqName(it) == "$pkg.$name" }
      // A distinct `IrSimpleFunction` per transformed copy would defeat `singleOrNull`, so collapse by
      // source fqName plus the full lowered parameter shape.
      .distinctBy { f ->
        f.parameters.joinToString(",") { "${it.kind}:${it.type.classFqName?.asString()}" }
      }
    if (fromCallSites.isNotEmpty()) return fromCallSites
    return runCatching {
      pluginContext.referenceFunctions(CallableId(FqName(pkg), Name.identifier(name))).map { it.owner }
    }.getOrDefault(emptyList())
  }

  /**
   * Resolves the curated composable value EXITs (`collectAsStateWithLifecycle()`, `collectAsState()`, …).
   * The op-14 id is receiver-only, `"<fqName>(<receiver type fqName>)".hashCode()`, as the producer's
   * `composableValueCallOps` bakes it (it bails on any supplied user argument, so `argCount` is always 1).
   * Unresolved or unlowered entries are skipped with one log.
   */
  private fun resolveCuratedValueExits(
    loweredCallees: Collection<IrSimpleFunction>,
  ): List<ResolvedCuratedValueExit> {
    val out = ArrayList<ResolvedCuratedValueExit>()
    for (spec in CURATED_VALUE_EXITS) {
      val fn = runCatching {
        resolveCuratedValueExitTarget(spec, curatedValueExitPool(spec.pkg, spec.name, loweredCallees))
      }.getOrNull()
      if (fn == null) {
        trace(
          "curated value EXIT `${spec.pkg}.${spec.name}(${spec.receiverFq})` did not resolve as a " +
            "Compose-LOWERED extension — skipped. (No call site in this module, and the classpath fallback " +
            "hands back the un-lowered metadata shape.)",
        )
        continue
      }
      val idString = "${spec.pkg}.${spec.name}(${spec.receiverFq})"
      out.add(ResolvedCuratedValueExit(idString.hashCode(), idString, fn))
    }
    return out
  }

  /**
   * The curated value-EXIT overload picked out of [pool] ([curatedValueExitPool]): a top-level, non-inline
   * extension on [CuratedValueExitSpec.receiverFq] whose declared user parameters
   * ([hotswanSourceValueParams]) equal the spec exactly. It must be the lowered symbol, carrying
   * `$composer` (otherwise a call built against it would target a signature that does not exist in the
   * artifact), and, since every user parameter is omitted under the receiver-only contract, a `$default`
   * word to mask them when any exist.
   */
  private fun resolveCuratedValueExitTarget(
    spec: CuratedValueExitSpec,
    pool: List<IrSimpleFunction>,
  ): IrSimpleFunction? {
    val fn = pool
      .singleOrNull { f ->
        val ext = f.parameters.filter { it.kind == IrParameterKind.ExtensionReceiver }
        !f.isInline &&
          f.parameters.none { it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.Context } &&
          ext.size == 1 && ext.first().type.classFqName?.asString() == spec.receiverFq &&
          f.hotswanSourceValueParams().map { it.type.classFqName?.asString() } == spec.declaredParamFqs
      } ?: return null
    if (fn.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return null
    if (spec.declaredParamFqs.isNotEmpty() &&
      fn.parameters.none { it.name.asString().startsWith(PARAM_DEFAULT) }
    ) {
      return null
    }
    return fn
  }

  /**
   * Resolves the curated resource value EXITs (`stringResource(StringResource)`,
   * `painterResource(DrawableResource)`, without `formatArgs`). The op-14 id is
   * `"<pkg>.<name>(<paramFq>)"`, as the producer's [resourceValueCallOps] bakes it. Entries that do not
   * resolve (a classpath without Compose Multiplatform resources) or resolve only to the unlowered shape
   * are skipped with one log.
   */
  private fun resolveCuratedValueParamExits(
    loweredCallees: Collection<IrSimpleFunction>,
  ): List<ResolvedCuratedValueExit> {
    val out = ArrayList<ResolvedCuratedValueExit>()
    for (spec in CURATED_VALUE_PARAM_EXITS) {
      val fn = runCatching {
        resolveCuratedValueParamExitTarget(spec, curatedValueExitPool(spec.pkg, spec.name, loweredCallees))
      }.getOrNull()
      if (fn == null) {
        trace(
          "curated resource value EXIT `${spec.pkg}.${spec.name}(${spec.paramFq})` did not resolve as a " +
            "Compose-LOWERED function — skipped. (No call site in this module, and the classpath fallback " +
            "hands back the un-lowered metadata shape.)",
        )
        continue
      }
      val idString = "${spec.pkg}.${spec.name}(${spec.paramFq})"
      out.add(ResolvedCuratedValueExit(idString.hashCode(), idString, fn, receiverIsValueParam = true))
    }
    return out
  }

  /**
   * The curated resource value-EXIT overload picked out of [pool] ([curatedValueExitPool]): a top-level,
   * non-inline function in [spec.pkg] with no receiver, exactly one non-vararg source value parameter of
   * type [spec.paramFq] (so only the overload without `formatArgs`), returning [spec.returnFq], and
   * lowered (carrying `$composer`).
   */
  private fun resolveCuratedValueParamExitTarget(
    spec: CuratedValueParamExitSpec,
    pool: List<IrSimpleFunction>,
  ): IrSimpleFunction? {
    val fn = pool
      .singleOrNull { f ->
        !f.isInline &&
          f.parameters.none {
            it.kind == IrParameterKind.DispatchReceiver ||
              it.kind == IrParameterKind.ExtensionReceiver ||
              it.kind == IrParameterKind.Context
          } &&
          f.returnType.classFqName?.asString() == spec.returnFq &&
          f.hotswanSourceValueParams().let { ps ->
            ps.size == 1 && ps[0].type.classFqName?.asString() == spec.paramFq && ps[0].varargElementType == null
          }
      } ?: return null
    if (fn.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return null
    return fn
  }

  /**
   * Resolves the curated `animate*AsState(target)` value EXITs. The op-14 id is
   * `"<pkg>.<name>(<targetFq>)"`, as the producer's [animateAsStateValueCallOps] bakes it. Entries that do
   * not resolve (no Compose animation on the classpath) or resolve only to the unlowered shape are skipped
   * with one log.
   */
  private fun resolveCuratedAnimateAsStateExits(
    loweredCallees: Collection<IrSimpleFunction>,
  ): List<ResolvedCuratedValueExit> {
    val out = ArrayList<ResolvedCuratedValueExit>()
    for (spec in ANIMATE_AS_STATE_EXITS) {
      val fn = runCatching {
        resolveCuratedAnimateAsStateTarget(spec, curatedValueExitPool(spec.pkg, spec.name, loweredCallees))
      }.getOrNull()
      if (fn == null) {
        trace(
          "curated animate*AsState value EXIT `${spec.pkg}.${spec.name}(${spec.targetFq})` did not resolve " +
            "as a Compose-LOWERED function — skipped. (No call site in this module, and the classpath " +
            "fallback hands back the un-lowered metadata shape.)",
        )
        continue
      }
      val idString = "${spec.pkg}.${spec.name}(${spec.targetFq})"
      out.add(ResolvedCuratedValueExit(idString.hashCode(), idString, fn, isAnimateAsState = true))
      // The two-argument variant that also supplies the spec (`animateColorAsState(target, animationSpec =
      // tween(…))`). Its id folds in the spec parameter's declared type, mirrored by the producer's
      // `animateAsStateValueCallOps`.
      val specParam = fn.hotswanSourceValueParams().drop(1).firstOrNull { it.name.asString() == "animationSpec" }
      val specFq = specParam?.type?.classFqName?.asString()
      if (specFq != null) {
        val id2 = "${spec.pkg}.${spec.name}(${spec.targetFq},$specFq)"
        out.add(
          ResolvedCuratedValueExit(id2.hashCode(), id2, fn, isAnimateAsState = true, suppliedLeading = 2),
        )
      }
    }
    return out
  }

  /**
   * Resolves the curated Flow-receiver argument-carrying collect exits. The op-14 id is
   * `"<pkg>.<name>(kotlinx.coroutines.flow.Flow,<initialParamToken>)"`, as the producer's
   * `flowArgValueCallOps` bakes it (the token from [bareTpTokenOrFq] over the declared initial parameter).
   * Entries that do not resolve (library absent, or only the unlowered shape) are skipped with one log.
   */
  private fun resolveCuratedFlowArgValueExits(
    loweredCallees: Collection<IrSimpleFunction>,
  ): List<ResolvedCuratedValueExit> {
    val out = ArrayList<ResolvedCuratedValueExit>()
    for (spec in CURATED_FLOW_ARG_VALUE_EXITS) {
      val fn = runCatching {
        resolveCuratedFlowArgTarget(spec, curatedValueExitPool(spec.pkg, spec.name, loweredCallees))
      }.getOrNull()
      if (fn == null) {
        trace(
          "curated Flow-arg value EXIT `${spec.pkg}.${spec.name}($FLOW_FQN,<initial>)` did not resolve " +
            "as a Compose-LOWERED extension — skipped. (No call site in this module, and the classpath " +
            "fallback hands back the un-lowered metadata shape.)",
        )
        continue
      }
      val token = bareTpTokenOrFq(fn.hotswanSourceValueParams().first())
      val idString = "${spec.pkg}.${spec.name}($FLOW_FQN,$token)"
      out.add(ResolvedCuratedValueExit(idString.hashCode(), idString, fn, isFlowArg = true))
    }
    return out
  }

  /**
   * The cold-Flow overload picked out of [pool]: a top-level, non-inline extension on `Flow` (the
   * `StateFlow` receiver-only overload is disjoint by receiver) with a non-vararg initial value, trailing
   * parameter types exactly [CuratedFlowArgValueExitSpec.declaredParamFqs] (the pin that excludes the
   * required-`lifecycle` overload), `$composer`, and a `$default` word when trailing parameters exist.
   */
  private fun resolveCuratedFlowArgTarget(
    spec: CuratedFlowArgValueExitSpec,
    pool: List<IrSimpleFunction>,
  ): IrSimpleFunction? {
    val fn = pool
      .singleOrNull { f ->
        val ext = f.parameters.filter { it.kind == IrParameterKind.ExtensionReceiver }
        !f.isInline &&
          f.parameters.none { it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.Context } &&
          ext.size == 1 && ext.first().type.classFqName?.asString() == FLOW_FQN &&
          f.hotswanSourceValueParams().let { ps ->
            ps.isNotEmpty() && ps[0].varargElementType == null &&
              ps.drop(1).all { it.varargElementType == null } &&
              // The overload pin: the declared trailing parameter types must be the curated list, so the
              // overload with a required `lifecycle` (same name, receiver and id string) fails here.
              ps.drop(1).map { it.type.classFqName?.asString() } == spec.declaredParamFqs
          }
      } ?: return null
    if (fn.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return null
    if (fn.hotswanSourceValueParams().size > 1 &&
      fn.parameters.none { it.name.asString().startsWith(PARAM_DEFAULT) }
    ) {
      return null
    }
    return fn
  }

  /**
   * The curated `animate*AsState` overload picked out of [pool] ([curatedValueExitPool]): a top-level,
   * non-inline `@Composable` in [spec.pkg] with no receiver, not `@Deprecated` (which excludes the hidden
   * overload without `label`), whose first source value parameter is the [spec.targetFq] target, and which
   * carries both `$composer` and a `$default` word. Those prove it is the lowered symbol and that its
   * trailing parameters can be masked; the trailing parameters are not enumerated, since a klib may not
   * preserve their default expressions.
   */
  private fun resolveCuratedAnimateAsStateTarget(
    spec: CuratedAnimateAsStateSpec,
    pool: List<IrSimpleFunction>,
  ): IrSimpleFunction? {
    val fn = pool
      .singleOrNull { f ->
        !f.isInline &&
          f.annotationsCompat.none { it.type.classFqName?.asString() == DEPRECATED_FQN } &&
          f.parameters.none {
            it.kind == IrParameterKind.DispatchReceiver ||
              it.kind == IrParameterKind.ExtensionReceiver ||
              it.kind == IrParameterKind.Context
          } &&
          f.hotswanSourceValueParams().let { ps ->
            ps.isNotEmpty() &&
              ps[0].type.classFqName?.asString() == spec.targetFq &&
              ps[0].varargElementType == null &&
              ps.size >= 2 // a target + at least one trailing (defaulted) param to mask
          }
      } ?: return null
    // Must be the lowered symbol: `$composer` present, and a `$default` word to mask the trailing params.
    if (fn.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return null
    if (fn.parameters.none { it.name.asString().startsWith(PARAM_DEFAULT) }) return null
    return fn
  }

  /**
   * Resolves `rememberSaveable` as an argument-carrying value EXIT, so `var x by rememberSaveable { … }`
   * reloads with full saveable semantics (it is not inline, so the invoker calls the real function).
   * Admission is structural: every lowered overload shaped `[vararg inputs, …middles…, init]` whose middles
   * can be masked through `$default`. Compose 1.11 split the single four-parameter overload into five, so a
   * parameter-count pin would both miss and collide.
   *
   * Each overload registers under its own id (mirrored by the producer's `rememberSaveableExitId`): the
   * four-parameter plain-init one keeps `"…rememberSaveable(kotlin.Function0)"`; the others get
   * `"…rememberSaveable(kotlin.Function0,#<srcParamCount>[,#state])"`, with `#state` for a `MutableState`
   * init, since 1.11 has both a plain-init and a state-init four-parameter overload.
   */
  private fun resolveRememberSaveableExit(
    loweredCallees: Collection<IrSimpleFunction>,
  ): List<ResolvedCuratedValueExit> {
    val fns = runCatching {
      curatedValueExitPool(REMEMBER_SAVEABLE_PKG, REMEMBER_SAVEABLE_NAME, loweredCallees)
        .filter { f ->
          !f.isInline &&
            f.parameters.none {
              it.kind == IrParameterKind.DispatchReceiver ||
                it.kind == IrParameterKind.ExtensionReceiver ||
                it.kind == IrParameterKind.Context
            } &&
            f.hotswanSourceValueParams().let { ps ->
              ps.size >= 2 &&
                ps.first().varargElementType != null && // `vararg inputs`
                ps.last().type.classFqName?.asString()?.startsWith("kotlin.Function") == true && // `init`
                ps.drop(1).dropLast(1).all { it.varargElementType == null } && // sane middles
                // middles must be maskable through a `$default` word; a no-middles overload needs none
                (ps.size == 2 || f.parameters.any { it.name.asString().startsWith(PARAM_DEFAULT) })
            } &&
            f.parameters.any { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }
        }
    }.getOrNull().orEmpty()
    if (fns.isEmpty()) {
      trace(
        "curated rememberSaveable value EXIT did not resolve as a Compose-LOWERED function — skipped. " +
          "(No call site in this module, and the classpath fallback hands back the un-lowered shape.)",
      )
      return emptyList()
    }
    return fns.flatMap { fn ->
      val ps = fn.hotswanSourceValueParams()
      val stateInit = (ps.last().type as? IrSimpleType)
        ?.arguments?.lastOrNull()?.typeOrNull?.classFqName?.asString() == "androidx.compose.runtime.MutableState"
      val idString = when {
        ps.size == 4 && !stateInit -> "$REMEMBER_SAVEABLE_PKG.$REMEMBER_SAVEABLE_NAME(kotlin.Function0)"
        stateInit -> "$REMEMBER_SAVEABLE_PKG.$REMEMBER_SAVEABLE_NAME(kotlin.Function0,#${ps.size},#state)"
        else -> "$REMEMBER_SAVEABLE_PKG.$REMEMBER_SAVEABLE_NAME(kotlin.Function0,#${ps.size})"
      }
      val entries = mutableListOf(ResolvedCuratedValueExit(idString.hashCode(), idString, fn, isRememberSaveable = true))
      if (ps.size == 4 && !stateInit) {
        // The saver-carrying variant on the same overload: calls promoted by [RememberSaveablePromoter]
        // (`saver = hotswanEnumStateSaver(E.values())`) pass `args[1] = saver`; the per-enum saver itself
        // is registered as a function-registry bundle (see the promoted-enum fill).
        val hsaver = "$REMEMBER_SAVEABLE_PKG.$REMEMBER_SAVEABLE_NAME(kotlin.Function0,#hsaver)"
        entries += ResolvedCuratedValueExit(
          hsaver.hashCode(), hsaver, fn, isRememberSaveable = true, carriesSaver = true,
        )
      }
      entries
    }
  }

  /**
   * The stored `rememberSaveable` invoker: `rememberSaveable(<no inputs>, <dead saver>, <dead key>,
   * args[0] as () -> Any?, composer, 0, <mask>)`. The supplied parameter is the last one (`init`, compiled
   * code reconstructed by op 19). The `vararg inputs` argument is left null, as the compiler emits for
   * `rememberSaveable { … }`; a vararg has no mask bit but occupies source index 0, so `saver` and `key`
   * mask at indices 1 and 2. A wrong offset would make the callee read a placeholder as its saver; the bits
   * are pinned by a bytecode test against the compiler's own lowering.
   */
  private fun buildRememberSaveableExitInvokerLambda(
    registrar: IrSimpleFunction,
    exit: ResolvedCuratedValueExit,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val composerType =
      exit.fn.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    } // unused (baked $changed=0)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, exit.fn.symbol)
      val slot = eraseTypeArguments(call, exit.fn) // bound-respecting erasure
      val defaultWordSlots = ArrayList<Int>()
      val omittedUserParamBits = ArrayList<Int>()
      val sourceCount = exit.fn.hotswanSourceValueParams().size // per-overload since the 1.11 split
      var userParamIndex = 0
      for ((i, p) in exit.fn.parameters.withIndex()) {
        when {
          p.type.classFqName?.asString() == COMPOSER_FQN_STRING -> call.arguments[i] = irGet(composerParam)
          p.name.asString().startsWith(PARAM_CHANGED) -> call.arguments[i] = irInt(0)
          p.name.asString().startsWith(PARAM_DEFAULT) -> defaultWordSlots.add(i)
          p.varargElementType != null -> {
            // `vararg inputs`: the argument stays null (codegen materializes the empty array, as for a
            // no-inputs call site). No mask bit, but the source index advances.
            userParamIndex++
          }
          else -> {
            if (userParamIndex == sourceCount - 1) { // the last source param, `init`, filled from args[0]
              call.arguments[i] =
                irAs(arrayGet(argsParam, 0), p.type.classOrNull?.starProjectedType ?: slot(p.type))
            } else if (exit.carriesSaver && p.name.asString() == "saver") {
              // The saver-carrying form threads `args[1]` (the registered per-enum saver) instead of
              // masking; `key` below stays masked.
              call.arguments[i] =
                irAs(arrayGet(argsParam, 1), p.type.classOrNull?.starProjectedType ?: slot(p.type))
            } else { // `saver` / `key`: omitted, masked at their source index
              call.arguments[i] = deadPlaceholder(slot(p.type))
              omittedUserParamBits.add(userParamIndex)
            }
            userParamIndex++
          }
        }
      }
      for ((w, slotIdx) in defaultWordSlots.withIndex()) {
        var mask = 0
        for (bit in omittedUserParamBits) {
          if (bit / DEFAULT_BITS_PER_WORD == w) mask = mask or (1 shl (bit % DEFAULT_BITS_PER_WORD))
        }
        call.arguments[slotIdx] = irInt(mask)
      }
      call.type = anyNType
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(3).typeWith(argsArrayType, composerType, intType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * The stored resource value-EXIT invoker: a `Function3<Array<Any?>, Composer, Int, Any?>` whose body
   * calls the lowered resource `@Composable`, e.g. `stringResource(args[0] as StringResource, composer, 0)`.
   * Like [buildValueExitInvokerLambda], except that the single user parameter (the resource) is required,
   * so `args[0]` fills it, and any `$default` word is 0 (nothing omitted). The return (`String`,
   * `Painter`) is erased to `Any?`; the interpreter consumes it opaquely.
   */
  private fun buildValueParamExitInvokerLambda(
    registrar: IrSimpleFunction,
    exit: ResolvedCuratedValueExit,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val composerType =
      exit.fn.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    } // unused (baked $changed=0)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, exit.fn.symbol)
      val slot = eraseTypeArguments(call, exit.fn) // bound-respecting erasure
      for ((i, p) in exit.fn.parameters.withIndex()) {
        when {
          p.type.classFqName?.asString() == COMPOSER_FQN_STRING -> call.arguments[i] = irGet(composerParam)
          p.name.asString().startsWith(PARAM_CHANGED) -> call.arguments[i] = irInt(0)
          p.name.asString().startsWith(PARAM_DEFAULT) -> call.arguments[i] = irInt(0) // nothing omitted
          else -> // the single user param (the resource), filled from args[0]
            call.arguments[i] = irAs(
              arrayGet(argsParam, 0),
              p.type.classOrNull?.starProjectedType ?: slot(p.type),
            )
        }
      }
      call.type = anyNType
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(3).typeWith(argsArrayType, composerType, intType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * The Flow-receiver argument-carrying collect-exit invoker: `Fn(args[0] as Flow<*>, args[1] as <initial
   * erasure>, <dead placeholders…>, composer, 0, <mask>)`. Like [buildValueExitInvokerLambda] with one
   * supplied leading source parameter: the extension receiver comes from `args[0]`, the required initial
   * value from `args[1]`, and every trailing source parameter takes a dead placeholder with its `$default`
   * bit set. Bits are source-parameter indices, so bit 0 (the supplied initial value) stays clear and the
   * callee's own defaults run for the rest.
   */
  private fun buildFlowArgValueExitInvokerLambda(
    registrar: IrSimpleFunction,
    exit: ResolvedCuratedValueExit,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val composerType =
      exit.fn.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    } // unused (baked $changed=0)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, exit.fn.symbol)
      val slot = eraseTypeArguments(call, exit.fn) // bound-respecting erasure
      val source = exit.fn.hotswanSourceValueParams()
      val defaultWordSlots = ArrayList<Int>()
      val omittedBits = ArrayList<Int>()
      for ((i, p) in exit.fn.parameters.withIndex()) {
        when {
          p.kind == IrParameterKind.ExtensionReceiver ->
            call.arguments[i] =
              irAs(arrayGet(argsParam, 0), p.type.classOrNull?.starProjectedType ?: slot(p.type))
          p.type.classFqName?.asString() == COMPOSER_FQN_STRING -> call.arguments[i] = irGet(composerParam)
          p.name.asString().startsWith(PARAM_CHANGED) -> call.arguments[i] = irInt(0)
          p.name.asString().startsWith(PARAM_DEFAULT) -> defaultWordSlots.add(i)
          else -> {
            val srcIdx = source.indexOf(p)
            if (srcIdx == 0) { // the required initial value, filled from args[1]
              call.arguments[i] =
                irAs(arrayGet(argsParam, 1), p.type.classOrNull?.starProjectedType ?: slot(p.type))
            } else {
              call.arguments[i] = deadPlaceholder(slot(p.type))
              omittedBits.add(srcIdx)
            }
          }
        }
      }
      for ((w, wordSlot) in defaultWordSlots.withIndex()) {
        var mask = 0
        for (bit in omittedBits) {
          if (bit / DEFAULT_BITS_PER_WORD == w) mask = mask or (1 shl (bit % DEFAULT_BITS_PER_WORD))
        }
        call.arguments[wordSlot] = irInt(mask)
      }
      call.type = anyNType
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(3).typeWith(argsArrayType, composerType, intType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * One per-call-site specialization of a view-model acquisition callee ([VM_ACQUISITION_CALLEES]: Metro,
   * androidx, Koin and Hilt `viewModel` functions). The callee is typically inline and reified, so no
   * single generic invoker exists, but every call site names concrete type arguments, and a static call
   * with those types baked in inlines exactly like source (it is emitted before function inlining). The id
   * mirrors the producer: `"<fqName><t1[,t2]>(<supplied source indices ascending>)"`.
   */
  internal class MetroVmSpec(
    val idString: String,
    val fn: IrSimpleFunction,
    val typeArgs: List<IrType>,
    val supplied: List<Int>,
  )

  private fun metroVmSpecOf(call: IrCall): MetroVmSpec? = runCatching {
    val callee = call.symbol.owner
    var parent = callee.parent
    if (parent is IrClass) parent = parent.parent // climb a file-facade class (classpath-deserialized)
    val pkg = (parent as? IrPackageFragment)?.packageFqName?.asString() ?: return@runCatching null
    if ((pkg to callee.name.asString()) !in VM_ACQUISITION_CALLEES) return@runCatching null
    val typeArgs = ArrayList<IrType>(call.typeArguments.size)
    val typeFqs = ArrayList<String>(call.typeArguments.size)
    for (t in call.typeArguments) {
      val tt = t ?: return@runCatching null
      typeFqs += tt.classFqName?.asString() ?: return@runCatching null // a type-parameter-typed arg is not concrete
      // The invoker bakes this concrete type argument (the full type, nested arguments included) into the
      // generated registrar file, so every classifier in the type tree must be registrar-visible through
      // its whole enclosing chain. A file-private view-model class has a file-local klib `IdSignature`,
      // and referencing it from the registrar file fails serialization at the framework link ("No file for
      // …"); `viewModel<Wrap<PrivateThing>>()` fails the same way under a visible head classifier. The
      // producer declines the same site, so no id is emitted either.
      if (!isAutoVisibleTypeTree(tt)) return@runCatching null
      typeArgs += tt
    }
    // Supplied indices come from [hotswanSourceValueParams] directly: [suppliedSourceParamIndices] rejects
    // Compose-lowered callees, the shape a dependency view-model function has on Kotlin/Native. An omission
    // is servable through the `$default` bridge checked below, not through `hasDefaultValueCompat()`, because
    // Compose's lowering strips the parameter's default expression.
    //
    // Suppliedness must match the producer's pre-lowering view. Lowering materializes omitted defaulted
    // arguments at the call site, so non-null arguments are not proof; the call's constant `$default` words
    // (bit i set = source parameter i omitted) decide, and nullness is only the fallback for a callee
    // without one. A non-constant word declines the spec.
    val source = callee.hotswanSourceValueParams()
    val defaultWords = ArrayList<Int>()
    for ((idx, p) in callee.parameters.withIndex()) {
      if (p.name.asString().startsWith(PARAM_DEFAULT)) {
        val arg = call.arguments.getOrNull(idx)
        // An unset `$default` argument (only a hand- or half-lowered shape has one) carries no omission
        // signal, so it reads as word 0 and nullness decides. A set but non-constant word is underivable.
        val word = if (arg == null) 0 else (arg as? IrConst)?.value as? Int ?: return@runCatching null
        defaultWords.add(word)
      }
    }
    val supplied = ArrayList<Int>()
    for ((i, p) in source.withIndex()) {
      val idx = callee.parameters.indexOf(p)
      if (idx < 0) return@runCatching null
      val omittedByMask = defaultWords.isNotEmpty() &&
        ((defaultWords.getOrNull(i / DEFAULT_BITS_PER_WORD) ?: 0) shr (i % DEFAULT_BITS_PER_WORD)) and 1 == 1
      if (omittedByMask) continue
      if (call.arguments.getOrNull(idx) != null) supplied.add(i)
    }
    // The synthesized static call targets the artifact's real signature, so the callee must be the
    // Compose-lowered symbol (`$composer` present). A metadata-shape resolution (the JVM-jar view) is
    // declined: op-streams are only consumed on iOS, so a JVM compile loses nothing (as in
    // [autoComposableZeroArgFnExitEntry]), and building the invoker against it would fail.
    if (callee.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) {
      return@runCatching null
    }
    if (callee.isInline) {
      // Inline callees: Kotlin/Native and external (klib) callees only, mirroring the zero-argument
      // function-exit inline admission (the JVM backend rejects the unset-argument invoker). The invoker
      // masks an omitted parameter through the callee's `$default` word, which Compose gives inline
      // composables too ([buildMetroVmSpecInvokerLambda]).
      if (!pluginContext.platform.isNative()) return@runCatching null
      if (callee.fileOrNull != null) return@runCatching null
    } else if (supplied.size < source.size &&
      callee.parameters.none { it.name.asString().startsWith(PARAM_DEFAULT) }
    ) {
      return@runCatching null // an omission with no `$default` bridge cannot be masked
    }
    // Every supplied parameter must be pushable by the producer as an opaque value (an assisted factory
    // lambda goes through op 19); the invoker casts to the star-projected class, so function types are fine.
    val id = "$pkg.${callee.name.asString()}<${typeFqs.joinToString(",")}>(${supplied.sorted().joinToString(",")})"
    MetroVmSpec(id, callee, typeArgs, supplied.sorted())
  }.getOrNull()

  /**
   * The specialized invoker `{ args, c, _ -> metroViewModel<VM>(<supplied from args>, c, 0, mask) }`,
   * with the concrete type arguments baked in (no erasure: the inliner needs them to specialize the reified
   * body) and every omitted defaulted source parameter masked at its source index (`$default` is a real
   * parameter on a Compose-lowered `@Composable`). Supplied parameters fill from `args[k]` in ascending
   * source order, cast to the star-projected class (a function-typed assisted factory crosses as its
   * `FunctionN` erasure).
   */
  private fun buildMetroVmSpecInvokerLambda(
    registrar: IrSimpleFunction,
    spec: MetroVmSpec,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val composerType =
      spec.fn.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    } // baked $changed=0
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, spec.fn.symbol)
      for ((k, t) in spec.typeArgs.withIndex()) call.typeArguments[k] = t
      val source = spec.fn.hotswanSourceValueParams()
      val defaultWordSlots = ArrayList<Int>()
      val omittedBits = ArrayList<Int>()
      var argCursor = 0
      // As in [buildComposableGetterExitInvokerLambda]: an inline callee with a `$default` word is masked
      // like any other (`metroViewModel` is lowered with one in the metrox klib, its parameters carrying no
      // default); only one without the word leaves an omitted parameter unset for the inliner.
      val masked = spec.fn.parameters.any { it.name.asString().startsWith(PARAM_DEFAULT) }
      for ((i, p) in spec.fn.parameters.withIndex()) {
        when {
          p.type.classFqName?.asString() == COMPOSER_FQN_STRING -> call.arguments[i] = irGet(composerParam)
          p.name.asString().startsWith(PARAM_CHANGED) -> call.arguments[i] = irInt(0)
          p.name.asString().startsWith(PARAM_DEFAULT) -> defaultWordSlots.add(i)
          else -> {
            val srcIdx = source.indexOf(p)
            if (srcIdx in spec.supplied) {
              call.arguments[i] =
                irAs(arrayGet(argsParam, argCursor++), p.type.classOrNull?.starProjectedType ?: anyNType)
            } else if (!masked) {
              // No `$default` word: the source default is still on the declaration, where the inliner reads it.
            } else {
              call.arguments[i] = deadPlaceholder(p.type.classOrNull?.starProjectedType ?: anyNType)
              omittedBits.add(srcIdx)
            }
          }
        }
      }
      for ((w, slot) in defaultWordSlots.withIndex()) {
        var mask = 0
        for (bit in omittedBits) {
          if (bit / DEFAULT_BITS_PER_WORD == w) mask = mask or (1 shl (bit % DEFAULT_BITS_PER_WORD))
        }
        call.arguments[slot] = irInt(mask)
      }
      call.type = anyNType
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(3).typeWith(argsArrayType, composerType, intType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * The stored value-EXIT invoker for a receiver-only curated exit:
   * `Fn(args[0] as StateFlow<*>, <dead placeholders…>, composer, 0, <mask>)`. With `argCount` always 1,
   * every user parameter is omitted: the `$default` words are constants with a bit per user parameter (the
   * receiver has none), and each slot gets a [deadPlaceholder] the callee's prologue overwrites, including
   * `@Composable` defaults such as `LocalLifecycleOwner.current`. The `State<T>` return is erased to `Any?`.
   */
  private fun buildValueExitInvokerLambda(
    registrar: IrSimpleFunction,
    exit: ResolvedCuratedValueExit,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val composerType =
      exit.fn.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    } // unused (baked $changed=0)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, exit.fn.symbol)
      val slot = eraseTypeArguments(call, exit.fn) // bound-respecting erasure
      val defaultWordSlots = ArrayList<Int>()
      var omittedUserParams = 0
      for ((i, p) in exit.fn.parameters.withIndex()) {
        when {
          p.kind == IrParameterKind.ExtensionReceiver ->
            call.arguments[i] =
              irAs(arrayGet(argsParam, 0), p.type.classOrNull?.starProjectedType ?: slot(p.type))
          p.type.classFqName?.asString() == COMPOSER_FQN_STRING -> call.arguments[i] = irGet(composerParam)
          p.name.asString().startsWith(PARAM_CHANGED) -> call.arguments[i] = irInt(0)
          p.name.asString().startsWith(PARAM_DEFAULT) -> defaultWordSlots.add(i)
          else -> { // an omitted user param: dead placeholder; its constant mask bit is folded below
            call.arguments[i] = deadPlaceholder(slot(p.type))
            omittedUserParams++
          }
        }
      }
      for ((w, slot) in defaultWordSlots.withIndex()) {
        var mask = 0
        for (bit in 0 until omittedUserParams) {
          if (bit / DEFAULT_BITS_PER_WORD == w) mask = mask or (1 shl (bit % DEFAULT_BITS_PER_WORD))
        }
        call.arguments[slot] = irInt(mask)
      }
      call.type = anyNType // the declared return references the callee's own type parameter, so it is erased
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(3).typeWith(argsArrayType, composerType, intType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * The stored `animate*AsState` invoker, e.g. `animateColorAsState(args[0] as Color, <dead spec>,
   * <dead label>, <dead listener>, composer, 0, <mask>)`: the first
   * [ResolvedCuratedValueExit.suppliedLeading] source parameters (the target, plus the animation spec for
   * the two-argument variant) come from `args`, and every trailing one takes a [deadPlaceholder] with its
   * `$default` bit (its source index) set, so the callee runs its own defaults. The return is erased to
   * `Any?`.
   */
  private fun buildAnimateAsStateExitInvokerLambda(
    registrar: IrSimpleFunction,
    exit: ResolvedCuratedValueExit,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val composerType =
      exit.fn.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    } // unused (baked $changed=0)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, exit.fn.symbol)
      val slot = eraseTypeArguments(call, exit.fn) // bound-respecting erasure
      val defaultWordSlots = ArrayList<Int>()
      val omittedUserParamBits = ArrayList<Int>() // the source-value-param index of each omitted (masked) param
      var userParamIndex = 0 // position among source value params: 0..suppliedLeading-1 filled, rest masked
      for ((i, p) in exit.fn.parameters.withIndex()) {
        when {
          p.type.classFqName?.asString() == COMPOSER_FQN_STRING -> call.arguments[i] = irGet(composerParam)
          p.name.asString().startsWith(PARAM_CHANGED) -> call.arguments[i] = irInt(0)
          p.name.asString().startsWith(PARAM_DEFAULT) -> defaultWordSlots.add(i)
          else -> { // a source value param
            if (userParamIndex < exit.suppliedLeading) { // filled from args[k] in declaration order
              call.arguments[i] =
                irAs(arrayGet(argsParam, userParamIndex), p.type.classOrNull?.starProjectedType ?: slot(p.type))
            } else { // a trailing param: omitted (dead placeholder), mask bit recorded at its index
              call.arguments[i] = deadPlaceholder(slot(p.type))
              omittedUserParamBits.add(userParamIndex)
            }
            userParamIndex++
          }
        }
      }
      for ((w, slot) in defaultWordSlots.withIndex()) {
        var mask = 0
        for (bit in omittedUserParamBits) {
          if (bit / DEFAULT_BITS_PER_WORD == w) mask = mask or (1 shl (bit % DEFAULT_BITS_PER_WORD))
        }
        call.arguments[slot] = irInt(mask)
      }
      call.type = anyNType // the declared return references the callee's own type parameter, so it is erased
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(3).typeWith(argsArrayType, composerType, intType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * The `value` property of `State` (reads) or `MutableState` (writes), resolved from the classpath. The
   * rebind targets these rather than compose-runtime's `getValue`/`setValue` operators, which are inline
   * (no callable symbol survives into a klib consumer), while interface accessors are plain public members.
   */
  private fun stateValueProperty(mutable: Boolean): IrProperty? = runCatching {
    val classId = if (mutable) MUTABLE_STATE_CLASS_ID else STATE_CLASS_ID
    val cls = pluginContext.referenceClass(classId)?.owner ?: return@runCatching null
    cls.properties.firstOrNull { it.name.asString() == STATE_VALUE_PROP }
      ?.takeIf { if (mutable) it.setter != null else it.getter != null }
  }.getOrNull()

  /**
   * The curated `State.value` getter entries for the getter registry, with ids from the usual formula
   * (`"androidx.compose.runtime.State.value".hashCode()`) and invokers
   * `{ recv -> (recv as State<*>).value }` (see [buildGetterLambda]'s star projection). Covers `State` and
   * its primitive specializations. Empty, logged once, when compose-runtime is not on the classpath.
   */
  private fun stateValueGetterEntries(): List<Pair<IrClass, IrProperty>> {
    // `State` plus its primitive specializations (`IntState`, …), which `mutableIntStateOf` delegates read
    // through; the producer's `stateValueGetterId` admits the same family.
    val classIds = listOf(
      STATE_CLASS_ID,
      ClassId(FqName("androidx.compose.runtime"), Name.identifier("IntState")),
      ClassId(FqName("androidx.compose.runtime"), Name.identifier("LongState")),
      ClassId(FqName("androidx.compose.runtime"), Name.identifier("FloatState")),
      ClassId(FqName("androidx.compose.runtime"), Name.identifier("DoubleState")),
    )
    val entries = classIds.mapNotNull { id ->
      runCatching {
        val cls = pluginContext.referenceClass(id)?.owner ?: return@runCatching null
        val prop = cls.properties.firstOrNull { it.name.asString() == STATE_VALUE_PROP && it.getter != null }
          ?: return@runCatching null
        cls to prop
      }.getOrNull()
    }
    if (entries.isEmpty()) {
      trace("`androidx.compose.runtime.State.value` did not resolve on this classpath — State getter registration skipped.")
    }
    return entries
  }

  // ── Auto-collection admission guards, mirroring `OpStreamProducer` (built in the same compile): the
  // ── producer emits an op-13/op-11 id only for declarations these admit, so a divergence is an
  // ── unregistered id (rejected at install), never a mis-registered invoker.

  /** The visibility bar for anything the generated registrar references: public or internal. */
  private fun isAutoVisible(visibility: DescriptorVisibility): Boolean =
    visibility == DescriptorVisibilities.PUBLIC || visibility == DescriptorVisibilities.INTERNAL

  /** [isAutoVisible], or file-private and registered from its own file. Mirrors the producer's `isRegistrable`. */
  private fun isAutoRegistrable(fn: IrSimpleFunction): Boolean = isAutoVisible(fn.visibility) || isFilePrivate(fn)

  /** A `private` declaration whose parent is its file: the one visibility whose signature is file-anchored. */
  private fun isFilePrivate(decl: IrDeclaration): Boolean =
    (decl as? IrDeclarationWithVisibility)?.visibility == DescriptorVisibilities.PRIVATE &&
      runCatching { decl.parent }.getOrNull() is IrPackageFragment

  /**
   * `@<file salt>` for a file-private declaration, "" for any other, null when its file cannot be named;
   * identical to the producer's `filePrivateIdSuffix` (two files may each declare `private val Charcoal`).
   */
  private fun filePrivateIdSuffix(decl: IrDeclaration): String? {
    if (!isFilePrivate(decl)) return ""
    val path = runCatching { decl.fileOrNull?.fileEntry?.name }.getOrNull() ?: return null
    return "@" + DeltaFileLocalPromotion.saltOf(path)
  }

  /**
   * [isAutoVisible] applied to a container class and its whole enclosing chain. In
   * `private object Outer { object Inner }`, `Inner` says public but its klib signature is file-local, and a
   * registrar reference to it would become a throwing `IrLinkageError` at render. Used by every collector
   * that references a container (objects, singleton `val` owners, getter classes, enum entries). Mirrored by
   * `OpStreamProducer.isRegistrarVisibleChain`; change both together. A protected link counts as not
   * visible, since the registrar is not a subclass.
   */
  private fun isAutoVisible(cls: IrClass?): Boolean {
    var node: IrDeclarationWithVisibility? = cls ?: return false
    var hops = 0
    while (node != null && hops++ < MAX_VISIBILITY_CHAIN_HOPS) {
      if (!isAutoVisible(node.visibility)) return false
      // A file or package parent is not an `IrDeclarationWithVisibility`, so it ends the walk (a
      // top-level declaration). A local declaration's parent is a function with LOCAL visibility, so it is
      // rejected on the next iteration.
      node = node.parent as? IrDeclarationWithVisibility
    }
    return node == null // ran off the top cleanly; a 64-hop overrun is treated as not visible (defensive)
  }

  /**
   * [isAutoVisible] over a full type tree, for types baked whole into the registrar file (the view-model
   * invoker's type arguments): `viewModel<Wrap<PrivateThing>>()` has a visible head but a file-private
   * nested classifier. Star projections are fine; a bare type parameter is declined. Mirrored by
   * `OpStreamProducer.isRegistrarVisibleTypeTree`.
   */
  private fun isAutoVisibleTypeTree(type: IrType): Boolean {
    if (!isAutoVisible(type.classOrNull?.owner)) return false
    val simple = type as? IrSimpleType ?: return true // no arguments to carry a hidden classifier
    return simple.arguments.all { a ->
      val nested = (a as? IrTypeProjection)?.type ?: return@all true // a star projection is fine
      isAutoVisibleTypeTree(nested)
    }
  }

  /** `true` if [this] carries Compose's `@Stable` or `@Immutable` marker (the factory-function half). */
  private fun IrSimpleFunction.hasStabilityAnnotation(): Boolean =
    annotations.any {
      val fq = it.type.classFqName?.asString()
      fq == STABLE_FQN || fq == IMMUTABLE_FQN
    }

  /**
   * Stable-return-type admission: value class, enum, `@Stable`/`@Immutable`, or the stdlib set, with the
   * marker searched transitively up the supertype chain (Compose puts stability on base interfaces such as
   * `@Stable Shape` and `@Immutable CornerSize`, so `RoundedCornerShape` inherits it). Mirrors
   * `OpStreamProducer.isStableAutoReturnType`; bounded by depth and a visited set.
   */
  private fun isStableReturnClass(type: IrType): Boolean {
    val fq = type.classFqName?.asString() ?: return false
    if (fq in STDLIB_STABLE_RETURN_FQNS || fq.startsWith(KOTLINX_IMMUTABLE_PKG_PREFIX)) return true
    val cls = type.classOrNull?.owner ?: return false
    return hasStableClassContract(cls, HashSet(), 0)
  }

  /** The transitive stable-marker walk behind [isStableReturnClass] (mirrors the producer). */
  private fun hasStableClassContract(cls: IrClass, visited: MutableSet<IrClass>, depth: Int): Boolean {
    if (!visited.add(cls)) return false
    if (cls.isValue) return true
    if (cls.kind == ClassKind.ENUM_CLASS) return true
    if (cls.annotationsCompat.any {
        val annoFq = it.type.classFqName?.asString()
        annoFq == STABLE_FQN || annoFq == IMMUTABLE_FQN
      }
    ) {
      return true
    }
    if (depth >= MAX_STABLE_SUPERTYPE_WALK) return false
    return cls.superTypes.any { st ->
      st.classOrNull?.owner?.let { hasStableClassContract(it, visited, depth + 1) } == true
    }
  }

  /** Mirror of the producer's `isFunctionTypeInvoke`: `invoke` on `kotlin.Function{N}` or `ComposableFunction{N}`. */
  private fun IrSimpleFunction.isFunctionTypeInvoke(): Boolean {
    if (name.asString() != "invoke") return false
    val ownerFq = parameters.firstOrNull { it.kind == IrParameterKind.DispatchReceiver }
      ?.type?.classFqName?.asString()
      ?: (parent as? IrClass)?.fqNameWhenAvailable?.asString()
      ?: return false
    return ownerFq.startsWith("kotlin.Function") || ownerFq.startsWith(COMPOSABLE_FUNCTION_FQN_PREFIX)
  }

  /** Mirror of the producer's `isErasableBareTypeParam` (see its documentation for the `"?"` token). */
  private fun isErasableBareTypeParam(type: IrType, fn: IrSimpleFunction): Boolean {
    val tp = (type.classifierOrNull as? IrTypeParameterSymbol)?.owner ?: return false
    if (tp.isReified) return false
    if (fn.typeParameters.any { it.symbol == tp.symbol }) return true
    // A dispatch member of a generic class references the class's params (`Set.contains(element: T)`).
    return (fn.parent as? IrClass)?.typeParameters?.any { it.symbol == tp.symbol } == true
  }

  /**
   * Auto-factory admission, the post-lowering mirror of `OpStreamProducer.isAutoRegisterableFactory`: a
   * non-composable, non-accessor, non-suspend function (not a function-type `invoke`, inline only without
   * reified type parameters) with plain parameters and at most one receiver, visible to the registrar, and
   * returning Unit, an erasable type parameter, or a stable type (stability marker, value class, enum,
   * stdlib set or curated reactive source).
   */
  private fun isAutoRegisterableFactory(fn: IrSimpleFunction): Boolean = runCatching {
    if (fn.parameters.any { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return@runCatching false
    if (fn.annotationsCompat.any { it.type.classFqName == COMPOSABLE_FQN }) return@runCatching false
    if (fn.correspondingPropertySymbol != null) return@runCatching false
    if (fn.isSuspend) return@runCatching false
    // Mirror of the producer: calling a function value is op 50's job, so `Function1.invoke` (whose `R` return the erasure
    // below would otherwise admit) never registers.
    if (fn.isFunctionTypeInvoke()) return@runCatching false
    if (fn.isInline) {
      // Mirrors the producer's non-reified inline admission: a function-typed parameter takes the lambda
      // value the stream pushes, cast like any other argument and inlined like a function variable.
      if (fn.typeParameters.any { it.isReified }) return@runCatching false
    }
    var receivers = 0
    for (p in fn.parameters) {
      when (p.kind) {
        IrParameterKind.Context -> return@runCatching false
        IrParameterKind.DispatchReceiver, IrParameterKind.ExtensionReceiver -> {
          receivers++
          if (p.type.classFqName == null) return@runCatching false
        }
        else -> {
          if (p.varargElementType != null) return@runCatching false
          if (p.name.asString().startsWith("$")) return@runCatching false
          val pfq = p.type.classFqName?.asString()
          if (pfq == null) {
            // A bare type-parameter regular parameter (`Set.contains(element: T)`) is admissible: the
            // invoker casts to the erasure. Mirrors the producer's `isErasableBareTypeParam`.
            if (!isErasableBareTypeParam(p.type, fn)) return@runCatching false
          } else {
            // A composable-function-typed param renders differently before and after lowering; excluded on both sides.
            if (pfq.startsWith(COMPOSABLE_FUNCTION_FQN_PREFIX) || isContentLambdaParam(p)) return@runCatching false
          }
        }
      }
    }
    if (receivers > 1) return@runCatching false
    // A return typed by a non-reified type parameter, the callee's own (`find`'s `T?`) or its generic class's
    // (`Map.get`'s `V?`): [buildFactoryInvokerLambda] types the call by the erasure, so the erased value is returned
    // as is. Mirrors the producer's admission.
    if (fn.returnType.classFqName == null) {
      return@runCatching isErasableBareTypeParam(fn.returnType, fn) && isAutoRegistrable(fn)
    }
    val retFq = fn.returnType.classFqName?.asString() ?: return@runCatching false
    if (retFq == "kotlin.Nothing") return@runCatching false
    // Unit-returning callees register too (the producer's statement-position form, e.g.
    // `focusRequester.requestFocus()` in a suspend-lambda body, result discarded by op 44). There is
    // nothing to coerce, so the stable-return requirement is waived. A Unit invoker the producer never
    // emits in value position is a spare id, the safe direction.
    if (retFq == "kotlin.Unit") return@runCatching isAutoRegistrable(fn)
    if (!isAutoRegistrable(fn)) return@runCatching false
    // A curated reactive-source return is admitted alongside the stable-value returns; the producer mirror
    // widens identically.
    fn.hasStabilityAnnotation() || isStableReturnClass(fn.returnType) ||
      retFq in REACTIVE_SOURCE_RETURN_FQNS
  }.getOrDefault(false)

  /**
   * A singleton-`val` read collected from a call site, or null. Mirrors the producer's
   * `singletonValReadOps`: an immutable public or internal `val` (or a file-private one) with a plain
   * getter (no composer, no extension receiver, no value parameters) in a stable container, i.e. an
   * `object` or companion member read off the object instance, or a top-level `val`.
   */
  private fun autoSingletonValEntry(expression: IrCall): AutoSingletonVal? = runCatching {
    val getter = expression.symbol.owner
    val property = getter.correspondingPropertySymbol?.owner ?: return@runCatching null
    if (property.isVar) return@runCatching null
    if (getter.parameters.any { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return@runCatching null
    if (getter.annotationsCompat.any { it.type.classFqName == COMPOSABLE_FQN }) return@runCatching null
    if (getter.parameters.any { it.kind == IrParameterKind.ExtensionReceiver || it.kind == IrParameterKind.Regular }) {
      return@runCatching null
    }
    if (!isAutoVisible(property.visibility) && !isFilePrivate(property)) return@runCatching null
    val dispatchIdx = getter.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
    if (dispatchIdx >= 0) {
      if (expression.arguments.getOrNull(dispatchIdx) !is IrGetObjectValue) return@runCatching null
      val owner = property.parent as? IrClass ?: return@runCatching null
      if (owner.kind != ClassKind.OBJECT) return@runCatching null
      if (!isAutoVisible(owner)) return@runCatching null
      val ownerFq = owner.fqNameWhenAvailable?.asString() ?: return@runCatching null
      AutoSingletonVal("$ownerFq.${property.name.asString()}()", property, owner.symbol)
    } else {
      if (property.parent !is IrPackageFragment) return@runCatching null // mirrors the producer's container gate
      var parent = getter.parent
      if (parent is IrClass) parent = parent.parent // climb a file-facade class (classpath-deserialized)
      val pkg = (parent as? IrPackageFragment)?.packageFqName?.asString() ?: return@runCatching null
      val name = property.name.asString()
      val suffix = filePrivateIdSuffix(property) ?: return@runCatching null
      AutoSingletonVal((if (pkg.isEmpty()) name else "$pkg.$name") + "()" + suffix, property, null)
    }
  }.getOrNull()

  /**
   * A `Res.string.foo` / `Res.drawable.foo` accessor read collected from a call site, or null. Mirrors the
   * producer's [resAccessorReadOps]: an extension `val` (no dispatch receiver, exactly one extension
   * receiver, no value parameters, not `@Composable`) returning `StringResource` or `DrawableResource`,
   * read off a generated singleton object. Registered as a zero-argument invoker `{ _ -> Res.string.foo }`
   * with id `"<receiver object fq>.<name>()"`, so `foo` on `Res.string` and on `Res.drawable` never
   * collide.
   */
  private fun resAccessorEntry(expression: IrCall): AutoSingletonVal? = runCatching {
    val getter = expression.symbol.owner
    val property = getter.correspondingPropertySymbol?.owner ?: return@runCatching null
    if (getter.annotationsCompat.any { it.type.classFqName == COMPOSABLE_FQN }) return@runCatching null
    if (getter.parameters.any { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return@runCatching null
    if (!isAutoVisible(property.visibility)) return@runCatching null
    if (getter.parameters.any { it.kind == IrParameterKind.DispatchReceiver }) return@runCatching null
    val extParams = getter.parameters.filter { it.kind == IrParameterKind.ExtensionReceiver }
    if (extParams.size != 1) return@runCatching null
    if (getter.parameters.any { it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context }) {
      return@runCatching null
    }
    val retFq = getter.returnType.classFqName?.asString()
    if (retFq != STRING_RESOURCE_FQN && retFq != DRAWABLE_RESOURCE_FQN) return@runCatching null
    val extIdx = getter.parameters.indexOfFirst { it.kind == IrParameterKind.ExtensionReceiver }
    val recvObj = expression.arguments.getOrNull(extIdx) as? IrGetObjectValue ?: return@runCatching null
    val owner = recvObj.symbol.owner
    if (owner.kind != ClassKind.OBJECT) return@runCatching null
    val ownerFq = owner.fqNameWhenAvailable?.asString() ?: return@runCatching null
    AutoSingletonVal(
      "$ownerFq.${property.name.asString()}()",
      property,
      ownerObject = null,
      extensionReceiverObject = owner.symbol,
    )
  }.getOrNull()

  /**
   * A one-receiver getter read collected from a call site, or null; mirrors the producer's
   * `memberGetterHopOps`. Registered through the theme-getter machinery ([buildGetterRegisterCall]) under
   * the anchor class from [getterHopAnchorClass], which both names the id and is the cast target, so member
   * and extension getters need no separate path.
   */
  private fun autoGetterEntry(getter: IrSimpleFunction): Pair<IrClass, IrProperty>? = runCatching {
    val property = getter.correspondingPropertySymbol?.owner ?: return@runCatching null
    if (property.isVar) return@runCatching null
    if (!isAutoVisible(property.visibility)) return@runCatching null
    val cls = getterHopAnchorClass(getter, property) ?: return@runCatching null
    if (!isAutoVisible(cls)) return@runCatching null
    if (cls.fqNameWhenAvailable == null) return@runCatching null
    cls to property
  }.getOrNull()

  /**
   * The anchor class of a one-receiver getter (id owner and cast target), or null. Mirrored by
   * `OpStreamProducer.getterHopAnchorClass`; change both together. The getter must take exactly one
   * parameter, a receiver: a dispatch receiver anchors on the declaring class, an extension receiver on its
   * type, which must be a non-null `object` (`Icons.Filled.Event`).
   */
  private fun getterHopAnchorClass(getter: IrSimpleFunction, property: IrProperty): IrClass? {
    if (getter.typeParameters.isNotEmpty()) return null
    val receiverParam = getter.parameters.singleOrNull() ?: return null
    return when (receiverParam.kind) {
      IrParameterKind.DispatchReceiver -> property.parent as? IrClass
      IrParameterKind.ExtensionReceiver -> {
        val type = receiverParam.type as? IrSimpleType ?: return null
        if (type.isMarkedNullable()) return null
        type.classOrNull?.owner?.takeIf { it.kind == ClassKind.OBJECT }
      }
      else -> null
    }
  }

  /**
   * A `@Composable` singleton-`val` getter read collected from a call site, or null; mirrors the producer's
   * `composableSingletonGetterOps`. The admission test is the lowered `$composer` parameter, and the symbol
   * is taken from the call site because a dependency's metadata declaration has no `$composer` and could
   * not be linked against.
   */
  private fun autoComposableGetterExitEntry(expression: IrCall): AutoComposableGetterExit? = runCatching {
    val getter = expression.symbol.owner
    if (getter.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) {
      return@runCatching null // not a lowered composable accessor; the non-composable collector handles it
    }
    val property = getter.correspondingPropertySymbol?.owner ?: return@runCatching null
    if (property.isVar) return@runCatching null
    if (!isAutoVisible(property.visibility)) return@runCatching null
    // Every parameter must be the dispatch receiver or a Compose-synthesized one. A source value
    // parameter, extension receiver or context parameter implies a different arity contract than the
    // zero-argument op 14 the producer emits, so decline rather than register an invoker that would drop it.
    for (p in getter.parameters) {
      val synthesized = p.type.classFqName?.asString() == COMPOSER_FQN_STRING ||
        p.name.asString().startsWith(PARAM_CHANGED) || p.name.asString().startsWith(PARAM_DEFAULT)
      if (p.kind != IrParameterKind.DispatchReceiver && !synthesized) return@runCatching null
    }
    val dispatchIdx = getter.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
    if (dispatchIdx >= 0) {
      if (expression.arguments.getOrNull(dispatchIdx) !is IrGetObjectValue) return@runCatching null
      val owner = property.parent as? IrClass ?: return@runCatching null
      if (owner.kind != ClassKind.OBJECT) return@runCatching null
      if (!isAutoVisible(owner)) return@runCatching null
      val ownerFq = owner.fqNameWhenAvailable?.asString() ?: return@runCatching null
      AutoComposableGetterExit("$ownerFq.${property.name.asString()}()", getter, owner.symbol)
    } else {
      if (property.parent !is IrPackageFragment) return@runCatching null // mirrors the producer's container gate
      var parent = getter.parent
      if (parent is IrClass) parent = parent.parent // climb a file-facade class (classpath-deserialized)
      val pkg = (parent as? IrPackageFragment)?.packageFqName?.asString() ?: return@runCatching null
      val name = property.name.asString()
      AutoComposableGetterExit((if (pkg.isEmpty()) name else "$pkg.$name") + "()", getter, null)
    }
  }.getOrNull()

  /**
   * A zero-argument `@Composable` value-function call mapped to its EXIT entry, or null; the counterpart
   * of [autoComposableGetterExitEntry] and the mirror of the producer's `composableZeroArgFnCallOps`,
   * sharing its invoker. The id is `"<container>.<name>(#fn)"`, distinct from the getter's `"<name>()"`,
   * because `@Composable val foo` and `@Composable fun foo()` can coexist and must not share an invoker
   * (`#` never occurs in a type fqName). Inline callees are only admitted when external and on
   * Kotlin/Native.
   */
  private fun autoComposableZeroArgFnExitEntry(expression: IrCall): AutoComposableGetterExit? = runCatching {
    val fn = expression.symbol.owner
    if (fn.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) {
      return@runCatching null // not a lowered composable call
    }
    if (fn.correspondingPropertySymbol != null) return@runCatching null // accessors: the getter collector
    // Inline is admitted on Kotlin/Native only, for external (klib) symbols only, without reified type
    // parameters (`rememberCoroutineScope`): the generated call is inlined by the Kotlin/Native backend.
    // The JVM backend rejects the unset-argument invoker, and op-streams are only consumed on iOS, so a JVM
    // compile loses nothing.
    if (fn.isInline) {
      if (!pluginContext.platform.isNative()) return@runCatching null
      if (fn.fileOrNull != null || fn.typeParameters.any { it.isReified }) return@runCatching null
    }
    if (fn.returnType.classFqName?.asString() == "kotlin.Unit") return@runCatching null // value-returning only
    if (!isAutoVisible(fn.visibility)) return@runCatching null
    // Source parameters are admitted when the lowered symbol can mask them: a `$default` word must exist
    // (the klib-stable proof that omissions can be masked, as for the curated resolvers), and none may be a
    // vararg (materialized at call sites, not masked). The producer's mirror also requires every one to be
    // omitted at the call site, so a supplied argument never reaches this invoker. An inline callee is
    // exempt: with a `$default` word (Compose lowers inline composables' defaults into it, e.g.
    // `rememberCoroutineScope`) it is masked like any other, and without one its defaults stay on the
    // declaration for the inliner.
    val sourceParams = fn.hotswanSourceValueParams()
    if (sourceParams.any { it.varargElementType != null }) return@runCatching null
    if (!fn.isInline && sourceParams.isNotEmpty() &&
      fn.parameters.none { it.name.asString().startsWith(PARAM_DEFAULT) }
    ) {
      return@runCatching null
    }
    for (p in fn.parameters) {
      val synthesized = p.type.classFqName?.asString() == COMPOSER_FQN_STRING ||
        p.name.asString().startsWith(PARAM_CHANGED) || p.name.asString().startsWith(PARAM_DEFAULT)
      if (p.kind != IrParameterKind.DispatchReceiver && p.kind != IrParameterKind.Regular && !synthesized) {
        return@runCatching null
      }
    }
    val dispatchIdx = fn.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
    if (dispatchIdx >= 0) {
      if (expression.arguments.getOrNull(dispatchIdx) !is IrGetObjectValue) return@runCatching null
      val owner = fn.parent as? IrClass ?: return@runCatching null
      if (owner.kind != ClassKind.OBJECT) return@runCatching null
      if (!isAutoVisible(owner)) return@runCatching null
      val ownerFq = owner.fqNameWhenAvailable?.asString() ?: return@runCatching null
      AutoComposableGetterExit("$ownerFq.${fn.name.asString()}(#fn)", fn, owner.symbol)
    } else {
      var parent = fn.parent
      if (parent is IrClass) parent = parent.parent // climb a file-facade class (classpath-deserialized)
      val pkg = (parent as? IrPackageFragment)?.packageFqName?.asString() ?: return@runCatching null
      val name = fn.name.asString()
      AutoComposableGetterExit((if (pkg.isEmpty()) name else "$pkg.$name") + "(#fn)", fn, null)
    }
  }.getOrNull()

  /**
   * An argument-carrying `@Composable` value call mapped to its EXIT entry, or null; the registrar half of
   * the producer's `composableArgValueCallOps`. The id is the declared-signature contract
   * ([registeredContractIdString]) plus `@<omitted>` when defaults are used, so each call shape gets its
   * own invoker. The omitted set is read from the call's `$default` words ([omittedByDefaultMask]).
   * Registration may be wider than emission: a spare entry is dead code, a missing one a rejected stream.
   */
  private fun autoComposableArgValueExitEntry(expression: IrCall): AutoComposableGetterExit? = runCatching {
    val fn = expression.symbol.owner
    if (fn.parameters.none { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }) return@runCatching null
    // `@Composable` as the producer asks it: a Composer-typed parameter alone also admits Compose's own helpers
    // (`composableLambda(composer, key, tracked, block)`), and the ones the Compose compiler inserts
    // (`androidx.compose.runtime.internal`) exist in no source an op-stream is produced from.
    if (fn.annotationsCompat.none { it.type.classFqName == COMPOSABLE_FQN }) return@runCatching null
    val pkg = (fn.parent.let { if (it is IrClass) it.parent else it } as? IrPackageFragment)?.packageFqName?.asString()
    if (pkg == COMPOSE_RUNTIME_INTERNAL_PKG) return@runCatching null
    if (fn.correspondingPropertySymbol != null || fn.isInline) return@runCatching null
    val ret = fn.returnType.classFqName?.asString()
    if (ret == "kotlin.Unit" || ret == "kotlin.Nothing") return@runCatching null
    if (!isAutoVisible(fn.visibility)) return@runCatching null
    if (fn.parameters.any { it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.Context }) {
      return@runCatching null
    }
    if (!typeParamsErasable(fn)) return@runCatching null
    val source = fn.hotswanSourceValueParams()
    // A vararg travels as one list the invoker turns back into its array; a primitive vararg has its own array class.
    if (source.any { p -> p.varargElementType?.let { it.isPrimitiveType() || it.isUnsignedType() } == true }) {
      return@runCatching null
    }
    if (source.any { it.varargElementType != null } && toTypedArraySymbol == null) return@runCatching null
    val omitted = omittedByDefaultMask(fn, expression) ?: return@runCatching null
    val hasReceiver = fn.parameters.any { it.kind == IrParameterKind.ExtensionReceiver }
    if (!hasReceiver && source.indices.all { it in omitted }) return@runCatching null // the `(#fn)` family owns it
    val contract = registeredContractIdString(fn) ?: return@runCatching null
    val id = if (omitted.isEmpty()) contract else "$contract@${omitted.sorted().joinToString(",")}"
    AutoComposableGetterExit(id, fn, null, supplied = source.indices.filterTo(LinkedHashSet()) { it !in omitted })
  }.getOrNull()

  /**
   * `kotlin.collections.toTypedArray` over a `Collection`: how the invoker turns the op-35 list a vararg
   * travels as back into the array the parameter takes. It is inline and reified, so the backend inlines it
   * into the invoker. Null leaves every vararg shape unregistered.
   */
  private val toTypedArraySymbol: IrSimpleFunctionSymbol? by lazy {
    runCatching {
      pluginContext.referenceFunctions(CallableId(FqName("kotlin.collections"), Name.identifier("toTypedArray"))).singleOrNull { s ->
        s.owner.parameters.singleOrNull()?.let {
          it.kind == IrParameterKind.ExtensionReceiver && it.type.classFqName?.asString() == "kotlin.collections.Collection"
        } == true
      }
    }.getOrNull()
  }

  /**
   * The source-parameter indices a lowered composable call leaves to their defaults: the bits set in the
   * `$default` words Compose wrote at the site, 31 per word. Null when a word is not a constant, so no
   * shape is guessed.
   */
  private fun omittedByDefaultMask(fn: IrSimpleFunction, call: IrCall): Set<Int>? {
    val omitted = HashSet<Int>()
    val words = fn.parameters.withIndex().filter { it.value.name.asString().startsWith(PARAM_DEFAULT) }
    for ((w, word) in words.withIndex()) {
      val mask = (call.arguments.getOrNull(word.index) as? IrConst)?.value as? Int ?: return null
      for (bit in 0 until DEFAULT_BITS_PER_WORD) {
        if (mask and (1 shl bit) != 0) omitted += w * DEFAULT_BITS_PER_WORD + bit
      }
    }
    return omitted
  }

  /**
   * The argument-carrying op-14 invoker: `args` holds the extension receiver (when the callee has one),
   * then each supplied source parameter in ascending order, as the producer pushed them; every omitted
   * parameter takes a dead placeholder and its `$default` bit, so the callee runs its own default.
   * [buildFlowArgValueExitInvokerLambda] is the same shape for one curated callee. A generic callee's return
   * is erased to `Any?` (its `T` would dangle in the registrar's file); any other keeps its natural type, so
   * a value class boxes correctly.
   */
  private fun buildComposableArgValueExitInvokerLambda(
    registrar: IrSimpleFunction,
    exit: AutoComposableGetterExit,
  ): IrFunctionExpression {
    val fn = exit.getter
    val supplied = exit.supplied.orEmpty()
    val anyNType = pluginContext.irBuiltIns.anyNType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val composerType = fn.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    val argsParam = lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    }
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    } // unused (baked $changed=0)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, fn.symbol)
      val slot = eraseTypeArguments(call, fn)
      val source = fn.hotswanSourceValueParams()
      var next = if (fn.parameters.any { it.kind == IrParameterKind.ExtensionReceiver }) 1 else 0
      val defaultWordSlots = ArrayList<Int>()
      val omittedBits = ArrayList<Int>()
      for ((i, p) in fn.parameters.withIndex()) {
        when {
          p.kind == IrParameterKind.ExtensionReceiver -> call.arguments[i] = irAs(arrayGet(argsParam, 0), slot(p.type))
          p.type.classFqName?.asString() == COMPOSER_FQN_STRING -> call.arguments[i] = irGet(composerParam)
          p.name.asString().startsWith(PARAM_CHANGED) -> call.arguments[i] = irInt(0)
          p.name.asString().startsWith(PARAM_DEFAULT) -> defaultWordSlots.add(i)
          else -> {
            val s = source.indexOf(p)
            val element = p.varargElementType
            if (element != null) {
              // The producer pushed the elements as one list (op 35); turn it back into the parameter's array.
              val erased = slot(element)
              val list = irAs(arrayGet(argsParam, next++), pluginContext.irBuiltIns.collectionClass.typeWith(erased))
              call.arguments[i] = irCall(toTypedArraySymbol!!, pluginContext.irBuiltIns.arrayClass.typeWith(erased)).apply {
                typeArguments[0] = erased
                arguments[0] = list
              }
            } else if (s in supplied) {
              call.arguments[i] = irAs(arrayGet(argsParam, next++), slot(p.type))
            } else {
              call.arguments[i] = deadPlaceholder(slot(p.type))
              omittedBits.add(s)
            }
          }
        }
      }
      for ((w, wordSlot) in defaultWordSlots.withIndex()) {
        var mask = 0
        for (bit in omittedBits) {
          if (bit / DEFAULT_BITS_PER_WORD == w) mask = mask or (1 shl (bit % DEFAULT_BITS_PER_WORD))
        }
        call.arguments[wordSlot] = irInt(mask)
      }
      if (fn.typeParameters.isNotEmpty()) call.type = anyNType
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(3).typeWith(argsArrayType, composerType, intType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * The stored zero-argument getter-EXIT invoker, e.g. `MaterialTheme.getColorScheme(composer, 0)`, with
   * omitted defaults masked. `args` is unused: this family's ids (`"<owner>.<name>()"`,
   * `"<container>.<name>(#fn)"`) carry no parameter types, which is only safe because the producer requires
   * every source parameter to be omitted. Calls with supplied arguments use
   * [autoComposableArgValueExitEntry] instead. The native install route (`HotSwanBlocks.installNative`)
   * does not replace this path: it swaps a whole keyed body, not a nested value expression.
   */
  private fun buildComposableGetterExitInvokerLambda(
    registrar: IrSimpleFunction,
    exit: AutoComposableGetterExit,
  ): IrFunctionExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    val intType = pluginContext.irBuiltIns.intType
    val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType)
    val composerType =
      exit.getter.parameters.first { it.type.classFqName?.asString() == COMPOSER_FQN_STRING }.type
    val lambdaFn = newInvokerLambdaShell(registrar, anyNType)
    lambdaFn.addValueParameter {
      name = Name.identifier("args")
      type = argsArrayType
    } // unused (argCount 0)
    val composerParam = lambdaFn.addValueParameter {
      name = Name.identifier("composer")
      type = composerType
    }
    lambdaFn.addValueParameter {
      name = Name.identifier("changed")
      type = intType
    } // unused (baked 0)
    lambdaFn.body = DeclarationIrBuilder(pluginContext, lambdaFn.symbol).irBlockBody {
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, exit.getter.symbol)
      // A regular source parameter is omitted and masked (the entry admitted only the all-defaulted
      // shape): a dead placeholder in its slot and its `$default` bit set at its source index, so the callee
      // runs its own defaults natively (`rememberScrollState()`'s `initial = 0`). A truly zero-argument
      // getter or function sets no bits.
      val defaultWordSlots = ArrayList<Int>()
      val omittedBits = ArrayList<Int>()
      var userParamIndex = 0
      // Masked whenever the lowered callee has a `$default` word, inline or not: Compose lowers an inline
      // composable's defaults into that word too (`rememberCoroutineScope`'s `getContext` has no default in
      // the runtime klib), and the Kotlin/Native linker replaces a call leaving such a parameter unset with
      // an `IrLinkageError` throw. Only a callee without the word keeps its defaults on the declaration,
      // where the inliner materializes an unset argument.
      val masked = exit.getter.parameters.any { it.name.asString().startsWith(PARAM_DEFAULT) }
      for ((i, p) in exit.getter.parameters.withIndex()) {
        when {
          // `ownerObject` is non-null exactly when the getter has a dispatch receiver: both are derived
          // from the same `getter.parameters` in [autoComposableGetterExitEntry], so this cannot be null here.
          p.kind == IrParameterKind.DispatchReceiver -> call.arguments[i] = irGetObject(exit.ownerObject!!)
          p.type.classFqName?.asString() == COMPOSER_FQN_STRING -> call.arguments[i] = irGet(composerParam)
          p.name.asString().startsWith(PARAM_DEFAULT) -> defaultWordSlots.add(i)
          p.kind == IrParameterKind.Regular && !p.name.asString().startsWith("${'$'}") -> {
            if (masked) {
              call.arguments[i] = deadPlaceholder(p.type)
              omittedBits.add(userParamIndex)
            }
            userParamIndex++
          }
          else -> call.arguments[i] = irInt(0) // `$changed`
        }
      }
      for ((w, slotIdx) in defaultWordSlots.withIndex()) {
        var mask = 0
        for (bit in omittedBits) {
          if (bit / DEFAULT_BITS_PER_WORD == w) mask = mask or (1 shl (bit % DEFAULT_BITS_PER_WORD))
        }
        call.arguments[slotIdx] = irInt(mask)
      }
      if (call.type.classifierOrNull is IrTypeParameterSymbol) call.type = anyNType
      +irReturn(call)
    }
    return IrFunctionExpressionImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.functionN(3).typeWith(argsArrayType, composerType, intType, anyNType),
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )
  }

  /**
   * `<registry>.register(<id>, <invoker>)` against a runtime registry `object`, with the same name-matched
   * argument fill as [buildRegisterCall] and [buildGetterRegisterCall] (dispatch receiver = the registry
   * object, `id` by parameter name, the invoker in the remaining slot).
   */
  private fun IrBuilderWithScope.buildRegistryRegisterCall(
    registerSymbol: IrSimpleFunctionSymbol,
    registryObject: IrClassSymbol,
    id: Int,
    invoker: IrExpression,
  ): IrExpression {
    // One choke point for every registry registration, so the id manifest cannot miss a call site.
    recordRegisteredId(
      when (registryObject) {
        valueExitRegistryObject -> REG_VALUE_EXIT
        lambdaRegistryObject -> REG_LAMBDA
        else -> REG_FN
      },
      id,
    )
    val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, registerSymbol)
    for ((i, p) in registerSymbol.owner.parameters.withIndex()) {
      call.arguments[i] = when {
        p.kind == IrParameterKind.DispatchReceiver -> irGetObject(registryObject)
        p.name.asString() == PARAM_ID -> irInt(id)
        else -> invoker
      }
    }
    return call
  }

  /** `true` if [fn] has a lowered `@Composable` lambda parameter (content that is a nested op-stream). */
  private fun hasContentLambdaParam(fn: IrSimpleFunction): Boolean =
    fn.parameters.any { isContentLambdaParam(it) }

  /**
   * `true` if [p] is a lowered `@Composable` lambda parameter: a `kotlin.FunctionN` whose type arguments
   * include `androidx.compose.runtime.Composer`. Compose rewrites `@Composable () -> Unit` to
   * `Function2<Composer, Int, Unit>` (and `@Composable (A) -> Unit` to `Function3<A, Composer, Int, Unit>`,
   * …), so a `Composer` among the type arguments distinguishes content lambdas from plain function
   * parameters. A bare `$composer` parameter (type `Composer`, not `FunctionN`) does not match.
   */
  private fun isContentLambdaParam(p: IrValueParameter): Boolean =
    p.kind == IrParameterKind.Regular && p.type.isLoweredComposableLambda()

  /** `args[index]` typed as `Any?` (avoids a dangling `Array<T>` type-parameter type from the raw `get`). */
  private fun IrBuilderWithScope.arrayGet(argsParam: IrValueParameter, index: Int): IrExpression {
    val get = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, arrayGetFn!!)
    for ((i, p) in arrayGetFn.owner.parameters.withIndex()) {
      get.arguments[i] = if (p.kind == IrParameterKind.DispatchReceiver) irGet(argsParam) else irInt(index)
    }
    get.type = pluginContext.irBuiltIns.anyNType
    return get
  }

  /** `args.size` typed `Int` (the runtime `argCount`, which selects the curated invokers' prefix branch). */
  private fun IrBuilderWithScope.arraySize(argsParam: IrValueParameter): IrExpression {
    val get = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, arraySizeGetter!!)
    for ((i, p) in arraySizeGetter.owner.parameters.withIndex()) {
      if (p.kind == IrParameterKind.DispatchReceiver) get.arguments[i] = irGet(argsParam)
    }
    get.type = pluginContext.irBuiltIns.intType
    return get
  }

  /**
   * Writes the filled registrar fqNames to `<module>/build/generated/hotswan-v2/exit-registrars.json`
   * (anchored off the first resolvable source path; [outputDirectory] is the JVM fallback) and the
   * registered ids next to it. Best-effort, never failing the compile, but it must degrade to absent rather
   * than stale: `build/` survives between builds, and the aggregator would read an old file as current and
   * inject registrars that no longer exist. So every path writes the real content (`[]` when nothing was
   * filled) or deletes the file and warns.
   */
  private fun writeRegistrarManifest(
    registrars: Collection<IrSimpleFunction>,
    thunks: Collection<IrSimpleFunction>,
    fqNames: Set<String>,
    domainTypes: Collection<IrClass> = emptyList(),
  ) {
    // Anchor candidates, in order: the registrars' source paths (a hand-declared registrar lives in a real
    // `.kt` file), the EXIT thunks' (a synthesized registrar has only a synthetic path, but the thunks it
    // registers are user source), then the domain types' (a module can qualify for a registrar on its
    // `@Serializable` classes alone, with no composable to anchor on). On Kotlin/Native, the only platform
    // this serves, [outputDirectory] is null, so without an anchor the manifest would not be written and the
    // module's registrar, and with it its domain types, would never be registered. Each candidate goes
    // through the same `src`-ancestor walk and the first that anchors wins; [outputDirectory] is the last
    // resort (JVM only).
    val candidatePaths = (registrars.asSequence() + thunks.asSequence() + domainTypes.asSequence())
      .mapNotNull { runCatching { it.fileOrNull?.fileEntry?.name }.getOrNull() }
      .filter { it.isNotBlank() }
    val outFile = sidecarBuildDir?.let { File(it, ExitRegistrarManifestWriter.RELATIVE_PATH) }
      ?: candidatePaths.firstNotNullOfOrNull { ExitRegistrarManifestWriter.outputFileFor(it, null) }
      ?: ExitRegistrarManifestWriter.outputFileFor(null, outputDirectory)
    if (outFile == null) {
      // No anchor at all, so the path is unknown and a previous build's file cannot be located to clear
      // it. This is the one remaining stale window, so it is reported.
      warn(
        "could not resolve a `${ExitRegistrarManifestWriter.RELATIVE_PATH}` path for this module (no " +
          "source-file anchor and no class-output dir), so the EXIT-registrar manifest was NOT refreshed. " +
          "If an earlier build wrote one it is now STALE, and the cross-module EXIT aggregation may " +
          "register registrars this build did not produce.",
      )
      return
    }
    // Written even when `fqNames` is empty: "this build filled no registrar" is a fact the aggregator must
    // see, and the empty array is how it sees it.
    runCatching {
      ExitRegistrarManifestWriter.write(outFile, fqNames)
      info("wrote ${fqNames.size} EXIT registrar(s) to ${outFile.absolutePath}")
    }.onFailure { e ->
      clearStaleSidecar(outFile, ExitRegistrarManifestWriter.RELATIVE_PATH, e)
    }
    // The registered-id sidecar, next to the fqName manifest and anchored the same way. A build-time
    // diagnostic, so a write failure must never fail the compile.
    val idsFile = File(outFile.parentFile, ExitRegistrarManifestWriter.IDS_FILE_NAME)
    runCatching {
      ExitRegistrarManifestWriter.writeIds(idsFile, registeredIdsByRegistry)
      val total = registeredIdsByRegistry.values.sumOf { it.size }
      info("wrote $total registered EXIT id(s) to ${idsFile.absolutePath}")
    }.onFailure { e ->
      clearStaleSidecar(idsFile, ExitRegistrarManifestWriter.IDS_FILE_NAME, e)
    }
  }

  /**
   * A sidecar write failed, so whatever is at [file] describes an earlier build. Deletes it (an absent
   * sidecar is a state every reader handles, a stale one is silently believed) and reports both the
   * original failure and whether the deletion worked. Never throws.
   */
  private fun clearStaleSidecar(file: File, label: String, cause: Throwable) {
    val cleared = runCatching { !file.exists() || file.delete() }.getOrDefault(false)
    warn(
      "failed to write `$label` (${cause::class.simpleName}: ${cause.message}) — " +
        if (cleared) {
          "deleted ${file.absolutePath} so it cannot be read as this build's; hot reload may fall back to " +
            "the slow leg until the next successful build."
        } else {
          "AND could not delete the previous build's ${file.absolutePath}, which is now STALE and will be " +
            "read as if it described this build. Delete it manually or run a clean build."
        },
    )
  }

  // ── Diagnostics ──────────────────────────────────────────────────────────────────────────────────
  //
  // Reported through the compiler's `MessageCollector` (stdout from the Kotlin daemon never reaches the
  // Gradle log), by consequence:
  //  - [trace]    `LOGGING`: per-spec detail ("did not resolve" is normal), only with `--debug`/`-verbose`.
  //  - [info]     `INFO`: per-module summaries, shown with `--info`.
  //  - [warn]     `WARNING`: hot reload is degraded (a registration category dropped, a cap hit).
  //  - [blackout] `STRONG_WARNING`: hot reload does nothing; survives `-nowarn`.
  // All are `runCatching`-wrapped so a diagnostic never fails a compile.

  /** Per-spec trace, `LOGGING` (only under `--debug` / `-verbose`). Safe to call per declaration. */
  private fun trace(msg: String) = report(CompilerMessageSeverity.LOGGING, msg)

  /** Per-module summary, `INFO` (shown with `--info`). At most one line each per module. */
  private fun info(msg: String) = report(CompilerMessageSeverity.INFO, msg)

  /** Hot reload is degraded: a category of reload stops working. Visible on a normal build. */
  private fun warn(msg: String) = report(CompilerMessageSeverity.WARNING, msg)

  /** Hot reload does nothing or HotSwan is broken. `STRONG_WARNING`, so `-nowarn` cannot hide it. */
  private fun blackout(msg: String) = report(CompilerMessageSeverity.STRONG_WARNING, msg)

  private fun report(severity: CompilerMessageSeverity, msg: String) {
    runCatching { messageCollector.report(severity, "[HotSwan v2] $msg") }
  }

  internal companion object {
    private val RELOAD_PKG: FqName = FqName("com.skydoves.compose.hotswan.reload")

    /**
     * The name given to a receiver-scoped lambda's extension receiver once [rebuiltLambda] re-creates it as
     * a leading regular parameter (its original `<this>` is a special name, not a legal parameter
     * identifier).
     */
    private val RECEIVER_SLOT_NAME: Name = Name.identifier("\$this")

    /**
     * The trailing envelope parameter names of [ReloadableAdapterInjector]'s baseline `ComposableLambda`
     * shell, which [adapterShellSourceParams] matches before treating a leading `aK` slot as an erased
     * source parameter.
     */
    private const val ADAPTER_SHELL_COMPOSER_NAME: String = "c"
    private const val ADAPTER_SHELL_CHANGED_NAME: String = "changed"
    private const val ADAPTER_SHELL_CHANGED1_NAME: String = "changed1"

    private val COMPOSABLE_THUNK_FQN: FqName =
      FqName("com.skydoves.compose.hotswan.reload.ComposableThunk")

    /** `@Composable`, the blanket-mode EXIT discriminator (every eligible one becomes an EXIT target). */
    private val COMPOSABLE_FQN: FqName = FqName("androidx.compose.runtime.Composable")

    private const val HOTSWAN_COMPOSABLE_THUNKS_FQN: String =
      "com.skydoves.compose.hotswan.reload.HotSwanComposableThunks"

    /** The per-module EXIT-registrar marker; every function annotated with it is filled by this pass. */
    private const val HOTSWAN_EXIT_REGISTRAR_FN_FQN: String =
      "com.skydoves.compose.hotswan.reload.HotSwanExitRegistrarFn"

    private val HOTSWAN_EXIT_REGISTRY_CLASS_ID: ClassId =
      ClassId(RELOAD_PKG, Name.identifier("HotSwanExitRegistry"))
    private val REGISTER_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanExitRegistry"),
      callableName = Name.identifier("register"),
    )
    private val REGISTER_CONTENT_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanExitRegistry"),
      callableName = Name.identifier("registerContent"),
    )

    /**
     * Scoped content (op 18), `HotSwanExitRegistry.registerScopedContent(id, invoker)`. Absent on an older
     * runtime, where scoped fills are skipped (the `registerContent` degradation contract).
     */
    private val REGISTER_SCOPED_CONTENT_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanExitRegistry"),
      callableName = Name.identifier("registerScopedContent"),
    )

    /** Multi-content (op 37); absent on an older runtime, where multi-content fills are skipped. */
    private val REGISTER_MULTI_CONTENT_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanExitRegistry"),
      callableName = Name.identifier("registerMultiContent"),
    )

    /** Arity-2 scoped content (op 40); same older-runtime degradation. */
    private val REGISTER_SCOPED2_CONTENT_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanExitRegistry"),
      callableName = Name.identifier("registerScoped2Content"),
    )

    /** Runtime registries (built in hotswan-ios), resolved like [HOTSWAN_EXIT_REGISTRY_CLASS_ID]. */
    private val HOTSWAN_CL_REGISTRY_CLASS_ID: ClassId =
      ClassId(RELOAD_PKG, Name.identifier("HotSwanCompositionLocalRegistry"))
    private val CL_REGISTER_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanCompositionLocalRegistry"),
      callableName = Name.identifier("register"),
    )
    private val HOTSWAN_GETTER_REGISTRY_CLASS_ID: ClassId =
      ClassId(RELOAD_PKG, Name.identifier("HotSwanGetterRegistry"))
    private val GETTER_REGISTER_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanGetterRegistry"),
      callableName = Name.identifier("register"),
    )
    private val COMPOSITION_LOCAL_CLASS_ID: ClassId =
      ClassId(FqName("androidx.compose.runtime"), Name.identifier("CompositionLocal"))

    /** The runtime omitted-default sentinel `object`, resolved like [HOTSWAN_EXIT_REGISTRY_CLASS_ID]. */
    private val HOTSWAN_DEFAULT_OMITTED_CLASS_ID: ClassId =
      ClassId(RELOAD_PKG, Name.identifier("HotSwanDefaultOmitted"))

    /** Runtime registries for the curated cross-library invokers, resolved like the registries above. */
    private val HOTSWAN_FN_REGISTRY_CLASS_ID: ClassId =
      ClassId(RELOAD_PKG, Name.identifier("HotSwanFunctionRegistry"))
    private val FN_REGISTER_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanFunctionRegistry"),
      callableName = Name.identifier("register"),
    )
    private val HOTSWAN_VALUE_EXIT_REGISTRY_CLASS_ID: ClassId =
      ClassId(RELOAD_PKG, Name.identifier("HotSwanValueExitRegistry"))
    private val VALUE_EXIT_REGISTER_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanValueExitRegistry"),
      callableName = Name.identifier("register"),
    )

    /** `HotSwanLambdaRegistry.register(id, factory)`, resolved like the other registries. */
    private val HOTSWAN_LAMBDA_REGISTRY_CLASS_ID: ClassId =
      ClassId(RELOAD_PKG, Name.identifier("HotSwanLambdaRegistry"))
    private val LAMBDA_REGISTER_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanLambdaRegistry"),
      callableName = Name.identifier("register"),
    )

    /**
     * The baseline-lambda fingerprint prefix hashed into the op-19 factory id. Must be identical to the
     * producer's `HOTSWAN_LAMBDA_FP_PREFIX` (`:interpreter-compiler-pre`): both derive the same formula,
     * and their agreement, pinned by a parity test, is the soundness contract.
     */
    private const val HOTSWAN_LAMBDA_FP_PREFIX: String = "HotSwanLambda|"

    /**
     * How far left the span window may grow while looking for a unique one. A window this wide already
     * means many byte-identical copies of the lambda in one file; giving up costs that lambda its fast path
     * and bounds the scan. Must match the producer.
     */
    private const val MAX_SPAN_LEFT_EXTENSION: Int = 512

    /**
     * The most free variables a capturing lambda literal may carry. Each capture costs one push op in every
     * emitting stream and one `args[i]` rebind here, so the cap bounds both; over the cap the lambda is
     * skipped. Must equal the producer's `MAX_LAMBDA_CAPTURES` (`:interpreter-compiler-pre`), which
     * documents the value.
     */
    private const val MAX_LAMBDA_CAPTURES: Int = 16

    /** `androidx.compose.runtime.State` (the receiver of the curated `.value` getter). */
    private val STATE_CLASS_ID: ClassId =
      ClassId(FqName("androidx.compose.runtime"), Name.identifier("State"))

    private val MUTABLE_STATE_CLASS_ID: ClassId =
      ClassId(FqName("androidx.compose.runtime"), Name.identifier("MutableState"))
    private const val STATE_VALUE_PROP: String = "value"

    /** The `rememberSaveable` EXIT's package and name (the id string interpolates both). */
    private const val REMEMBER_SAVEABLE_PKG: String = "androidx.compose.runtime.saveable"
    private const val HOTSWAN_IOS_PKG: String = "com.skydoves.compose.hotswan.ios"
    private const val REMEMBER_SAVEABLE_NAME: String = "rememberSaveable"

    // ── Domain-type registrar (the warm-restart restore seam) ─────────────────────────────────────────

    /** `kotlinx.serialization.Serializable`, the annotation that makes a class a domain type. */
    private val SERIALIZABLE_FQN: FqName = FqName("kotlinx.serialization.Serializable")

    /** `kotlinx.serialization.SerialName`; its `value` overrides the wire id a domain type is keyed by. */
    private val SERIALIZABLE_SERIAL_NAME_FQN: FqName = FqName("kotlinx.serialization.SerialName")

    /**
     * `com.skydoves.compose.hotswan.ios.hotSwanRegisterDomainType(KSerializer<T>)`, the runtime restore
     * seam (`HotSwanDomainCodecs.registerSerializable`). Resolved by fqName like every other hotswan-ios
     * symbol, so an absent or older runtime (or a non-iOS compile, where the package is not on the
     * classpath) skips the registrations instead of failing the build.
     */
    private val REGISTER_DOMAIN_TYPE_CALLABLE_ID: CallableId =
      CallableId(FqName(HOTSWAN_IOS_PKG), Name.identifier("hotSwanRegisterDomainType"))

    /** The kotlinx-serialization-generated companion accessor `T.serializer(): KSerializer<T>`. */
    private const val SERIALIZER_ACCESSOR_NAME: String = "serializer"

    // The curated type-fqName vocabulary (these strings are the id contract shared with the producer).
    private const val MODIFIER_FQN: String = "androidx.compose.ui.Modifier"
    private const val LAYOUT_PKG: String = "androidx.compose.foundation.layout"
    private const val DP_FQN: String = "androidx.compose.ui.unit.Dp"
    private const val PADDING_VALUES_FQN: String = "$LAYOUT_PKG.PaddingValues"
    private const val COLOR_FQN: String = "androidx.compose.ui.graphics.Color"
    private const val SHAPE_FQN: String = "androidx.compose.ui.graphics.Shape"
    private const val ALIGNMENT_FQN: String = "androidx.compose.ui.Alignment"
    private const val STATE_FLOW_FQN: String = "kotlinx.coroutines.flow.StateFlow"

    /** The `Modifier` companion accessor id string: `register(id) { _ -> Modifier }`. */
    private const val MODIFIER_COMPANION_ID_STRING: String = "androidx.compose.ui.Modifier.Companion()"

    /**
     * The curated Modifier-factory shortlist (`modifier = Modifier.padding(…)` chains are the most common
     * first refusal). [CuratedFactorySpec.declaredParamFqs] is each overload's full declared signature (the
     * id and resolution contract); [CuratedFactorySpec.requiredCount] is the API's leading run of parameters
     * without defaults (`padding(horizontal, vertical)` defaults both, `background(color, shape = Rect)`
     * requires only `color`), and the invoker serves every prefix at least that long. Scope-member factories
     * (`RowScope.weight`, `BoxScope.align`, …) are registered as member extensions, see below.
     */
    private val CURATED_MODIFIER_FACTORIES: List<CuratedFactorySpec> = listOf(
      CuratedFactorySpec(LAYOUT_PKG, "padding", listOf(DP_FQN)),
      CuratedFactorySpec(LAYOUT_PKG, "padding", listOf(DP_FQN, DP_FQN), requiredCount = 0),
      CuratedFactorySpec(LAYOUT_PKG, "padding", listOf(PADDING_VALUES_FQN)),
      CuratedFactorySpec(LAYOUT_PKG, "fillMaxSize", listOf("kotlin.Float"), requiredCount = 0),
      CuratedFactorySpec(LAYOUT_PKG, "fillMaxWidth", listOf("kotlin.Float"), requiredCount = 0),
      CuratedFactorySpec(LAYOUT_PKG, "fillMaxHeight", listOf("kotlin.Float"), requiredCount = 0),
      CuratedFactorySpec(LAYOUT_PKG, "size", listOf(DP_FQN)),
      CuratedFactorySpec(LAYOUT_PKG, "size", listOf(DP_FQN, DP_FQN)),
      CuratedFactorySpec(LAYOUT_PKG, "width", listOf(DP_FQN)),
      CuratedFactorySpec(LAYOUT_PKG, "height", listOf(DP_FQN)),
      CuratedFactorySpec(LAYOUT_PKG, "wrapContentSize", listOf(ALIGNMENT_FQN, "kotlin.Boolean"), requiredCount = 0),
      CuratedFactorySpec("androidx.compose.foundation", "background", listOf(COLOR_FQN, SHAPE_FQN), requiredCount = 1),
      CuratedFactorySpec("androidx.compose.ui.draw", "clip", listOf(SHAPE_FQN)),
      // `Modifier.then`, the one curated member entry: the producer emits `[13, THEN_ID, 2]` for every
      // explicit `.then(…)` link (its golden test pins the id), so leaving it unregistered would get any
      // stream containing one rejected at install.
      CuratedFactorySpec("androidx.compose.ui", "then", listOf(MODIFIER_FQN), memberOfFq = MODIFIER_FQN),
      // ── Scope members for scoped content (op 18): the `this`-scoped Modifier factories a Box, Row or
      // Column content body calls (`Modifier.weight(1f)`, `Modifier.align(…)`). Each is a member extension
      // (dispatch = the scope interface, extension = Modifier): the producer pushes the scope (the nested
      // `params[0]` under the op-18 contract) as `args[0]`, the Modifier receiver as `args[1]`, then the
      // supplied arguments (see `registeredCallOps`' two-receiver layout). `weight`'s `fill: Boolean = true`
      // is a trailing default (requiredCount = 1, the `.weight(1f)` prefix).
      CuratedFactorySpec(
        LAYOUT_PKG,
        "weight",
        listOf("kotlin.Float", "kotlin.Boolean"),
        requiredCount = 1,
        memberOfFq = "$LAYOUT_PKG.RowScope",
        memberExtensionFq = MODIFIER_FQN,
      ),
      CuratedFactorySpec(
        LAYOUT_PKG,
        "align",
        listOf("$ALIGNMENT_FQN.Vertical"),
        memberOfFq = "$LAYOUT_PKG.RowScope",
        memberExtensionFq = MODIFIER_FQN,
      ),
      CuratedFactorySpec(
        LAYOUT_PKG,
        "weight",
        listOf("kotlin.Float", "kotlin.Boolean"),
        requiredCount = 1,
        memberOfFq = "$LAYOUT_PKG.ColumnScope",
        memberExtensionFq = MODIFIER_FQN,
      ),
      CuratedFactorySpec(
        LAYOUT_PKG,
        "align",
        listOf("$ALIGNMENT_FQN.Horizontal"),
        memberOfFq = "$LAYOUT_PKG.ColumnScope",
        memberExtensionFq = MODIFIER_FQN,
      ),
      CuratedFactorySpec(
        LAYOUT_PKG,
        "align",
        listOf(ALIGNMENT_FQN),
        memberOfFq = "$LAYOUT_PKG.BoxScope",
        memberExtensionFq = MODIFIER_FQN,
      ),
      CuratedFactorySpec(
        LAYOUT_PKG,
        "matchParentSize",
        emptyList(),
        memberOfFq = "$LAYOUT_PKG.BoxScope",
        memberExtensionFq = MODIFIER_FQN,
      ),
    )

    private const val INTERACTION_PKG: String = "androidx.compose.foundation.interaction"
    private const val INTERACTION_SOURCE_FQN: String = "androidx.compose.foundation.interaction.InteractionSource"

    /** The curated composable value-EXIT shortlist (`collectAsState*` and similar; every user param defaulted). */
    private val CURATED_VALUE_EXITS: List<CuratedValueExitSpec> = listOf(
      CuratedValueExitSpec(
        "androidx.lifecycle.compose",
        "collectAsStateWithLifecycle",
        STATE_FLOW_FQN,
        listOf("androidx.lifecycle.LifecycleOwner", "androidx.lifecycle.Lifecycle.State", "kotlin.coroutines.CoroutineContext"),
      ),
      CuratedValueExitSpec(
        "androidx.compose.runtime",
        "collectAsState",
        STATE_FLOW_FQN,
        listOf("kotlin.coroutines.CoroutineContext"),
      ),
      // The InteractionSource family (`val focused by interactionSource.collectIsFocusedAsState()`): no
      // user parameters and an extension receiver, exactly the receiver-only shape.
      CuratedValueExitSpec(INTERACTION_PKG, "collectIsFocusedAsState", INTERACTION_SOURCE_FQN, emptyList()),
      CuratedValueExitSpec(INTERACTION_PKG, "collectIsPressedAsState", INTERACTION_SOURCE_FQN, emptyList()),
      CuratedValueExitSpec(INTERACTION_PKG, "collectIsHoveredAsState", INTERACTION_SOURCE_FQN, emptyList()),
      CuratedValueExitSpec(INTERACTION_PKG, "collectIsDraggedAsState", INTERACTION_SOURCE_FQN, emptyList()),
      // Decompose's `Value<T>.subscribeAsState(policy: SnapshotMutationPolicy<T> = …)`: its one user
      // parameter is defaulted, so the receiver-only invoker serves it. When Decompose is not on the
      // classpath, resolution skips it with one log (see `CuratedValueExitAbsenceTest`).
      CuratedValueExitSpec(
        "com.arkivanov.decompose.extensions.compose",
        "subscribeAsState",
        "com.arkivanov.decompose.value.Value",
        listOf("androidx.compose.runtime.SnapshotMutationPolicy"),
      ),
    )

    /** The cold-Flow receiver of the argument-carrying collect exits (mirrored by the producer). */
    private const val FLOW_FQN: String = "kotlinx.coroutines.flow.Flow"

    /**
     * The curated Flow-receiver argument-carrying collect exits. Mirrored in the producer's
     * `FLOW_ARG_VALUE_EXITS` (table and trailing-parameter pin); the id folds in the declared
     * initial-parameter token ([bareTpTokenOrFq]). The trailing lists name the defaulted overloads; the
     * `collectAsStateWithLifecycle` overload with a required `lifecycle` shares the id string and must
     * never resolve (see [CuratedFlowArgValueExitSpec.declaredParamFqs]).
     */
    private val CURATED_FLOW_ARG_VALUE_EXITS: List<CuratedFlowArgValueExitSpec> = listOf(
      CuratedFlowArgValueExitSpec(
        "androidx.lifecycle.compose",
        "collectAsStateWithLifecycle",
        listOf(
          "androidx.lifecycle.LifecycleOwner",
          "androidx.lifecycle.Lifecycle.State",
          "kotlin.coroutines.CoroutineContext",
        ),
      ),
      CuratedFlowArgValueExitSpec(
        "androidx.compose.runtime",
        "collectAsState",
        listOf("kotlin.coroutines.CoroutineContext"),
      ),
    )

    // Compose Multiplatform resource reads.
    private const val COMPOSE_RESOURCES_PKG: String = "org.jetbrains.compose.resources"
    private const val STRING_RESOURCE_FQN: String = "org.jetbrains.compose.resources.StringResource"
    private const val DRAWABLE_RESOURCE_FQN: String = "org.jetbrains.compose.resources.DrawableResource"

    /**
     * The curated resource value EXITs (`stringResource(StringResource): String`,
     * `painterResource(DrawableResource): Painter`, …, without `formatArgs`). The single value parameter
     * plays the receiver role; the id is `"<pkg>.<name>(<paramFq>)"`. The vararg `formatArgs` overload of
     * `stringResource` is not supported.
     */
    private val CURATED_VALUE_PARAM_EXITS: List<CuratedValueParamExitSpec> = listOf(
      CuratedValueParamExitSpec(COMPOSE_RESOURCES_PKG, "stringResource", STRING_RESOURCE_FQN, "kotlin.String"),
      CuratedValueParamExitSpec(
        COMPOSE_RESOURCES_PKG,
        "painterResource",
        DRAWABLE_RESOURCE_FQN,
        "androidx.compose.ui.graphics.painter.Painter",
      ),
      // vectorResource: the same single-required-parameter shape; the producer's name switch mirrors it.
      CuratedValueParamExitSpec(
        COMPOSE_RESOURCES_PKG,
        "vectorResource",
        DRAWABLE_RESOURCE_FQN,
        "androidx.compose.ui.graphics.vector.ImageVector",
      ),
      // rememberVectorPainter(image: ImageVector): VectorPainter, the icon-rendering partner of the two
      // above; trailing parameters of other overloads are excluded by the single-required-parameter pin.
      CuratedValueParamExitSpec(
        "androidx.compose.ui.graphics.vector",
        "rememberVectorPainter",
        "androidx.compose.ui.graphics.vector.ImageVector",
        "androidx.compose.ui.graphics.vector.VectorPainter",
      ),
    )

    // `animate*AsState(target)` value EXITs that forward their target argument.
    private const val ANIMATION_PKG: String = "androidx.compose.animation"
    private const val ANIMATION_CORE_PKG: String = "androidx.compose.animation.core"

    /**
     * The curated `animate*AsState` families, mirrored in the producer's `ANIMATE_AS_STATE_FAMILIES`: the
     * producer emits op 14 with `args[0]` = the target for a call to one of these, and this registrar
     * registers the current (non-`@Deprecated`) overload under `"<pkg>.<name>(<targetFq>)"`.
     * `animateColorAsState` is in [ANIMATION_PKG], the rest in [ANIMATION_CORE_PKG].
     */
    private val ANIMATE_AS_STATE_EXITS: List<CuratedAnimateAsStateSpec> = listOf(
      CuratedAnimateAsStateSpec(ANIMATION_PKG, "animateColorAsState", "androidx.compose.ui.graphics.Color"),
      CuratedAnimateAsStateSpec(ANIMATION_CORE_PKG, "animateDpAsState", "androidx.compose.ui.unit.Dp"),
      CuratedAnimateAsStateSpec(ANIMATION_CORE_PKG, "animateFloatAsState", "kotlin.Float"),
      CuratedAnimateAsStateSpec(ANIMATION_CORE_PKG, "animateIntAsState", "kotlin.Int"),
      CuratedAnimateAsStateSpec(ANIMATION_CORE_PKG, "animateOffsetAsState", "androidx.compose.ui.geometry.Offset"),
      CuratedAnimateAsStateSpec(ANIMATION_CORE_PKG, "animateSizeAsState", "androidx.compose.ui.geometry.Size"),
      CuratedAnimateAsStateSpec(ANIMATION_CORE_PKG, "animateRectAsState", "androidx.compose.ui.geometry.Rect"),
      CuratedAnimateAsStateSpec(ANIMATION_CORE_PKG, "animateIntOffsetAsState", "androidx.compose.ui.unit.IntOffset"),
      CuratedAnimateAsStateSpec(ANIMATION_CORE_PKG, "animateIntSizeAsState", "androidx.compose.ui.unit.IntSize"),
    )

    /** The `@Deprecated` marker, which excludes the hidden `animate*AsState` overload without `label`. */
    private const val DEPRECATED_FQN: String = "kotlin.Deprecated"

    private const val INVOKE_COMPOSABLE: String = "invokeComposable"
    private const val INVOKE_COMPOSABLE_WITH_CONTENT: String = "invokeComposableWithContent"
    private const val PARAM_ID: String = "id"
    private const val PARAM_ARGS: String = "args"
    private const val PARAM_CHANGED: String = "\$changed"
    private const val PARAM_DEFAULT: String = "\$default"

    /** Compose's `IrDefaultBitMaskValue` packs 31 default bits per `$default` Int word. */
    private const val DEFAULT_BITS_PER_WORD: Int = 31
    private const val COMPOSE_RUNTIME_INTERNAL_PKG: String = "androidx.compose.runtime.internal"

    /**
     * Compose's `$changed` layout (`ComposableFunctionBodyTransformer`): 10 parameter slots per Int word,
     * 3 bits each, packed from bit 1 upward (bit 0 of every word is the force-execute bit). Slot `s`
     * therefore lives in word `s / 10` at `(s % 10) * 3 + 1`.
     */
    private const val CHANGED_SLOTS_PER_WORD: Int = 10
    private const val CHANGED_BITS_PER_SLOT: Int = 3

    /**
     * `ParamState.Different`: "this argument definitely changed". The callee then skips its own
     * `changed`/`changedInstance` call for that slot (and the slot write it costs) and still executes its
     * body. It is the state a compiled caller's memoized `@Composable` lambda argument leads the callee to,
     * and what the interpreter's freshly built content lambda really is. Not `Static` (`0b011`), which would
     * also let the callee skip.
     */
    private const val PARAM_STATE_DIFFERENT: Int = 0b010

    /**
     * The `exit-registry-ids.json` bucket names, one per runtime registry. A consumer diffs the op-stream
     * manifest's emitted ids against these keys, so they are a stable contract:
     * `exit`/`exitContent`/`exitScopedContent` are the three `HotSwanExitRegistry` maps (ops 4/9, 6, 18),
     * the rest are the standalone registries (ops 10, 11, 13, 14, 19).
     */
    internal const val REG_EXIT: String = "exit"
    internal const val REG_EXIT_CONTENT: String = "exitContent"
    internal const val REG_EXIT_SCOPED: String = "exitScopedContent"
    internal const val REG_EXIT_MULTI: String = "exitMultiContent"
    internal const val REG_EXIT_SCOPED2: String = "exitScoped2Content"
    internal const val REG_CTOR: String = "ctor"
    internal const val REG_TYPE_TEST: String = "typeTest"
    internal const val REG_COMPOSITION_LOCAL: String = "compositionLocal"
    internal const val REG_GETTER: String = "getter"
    internal const val REG_FN: String = "fn"
    internal const val REG_VALUE_EXIT: String = "valueExit"

    /**
     * The curated view-model acquisition callees (per-call-site specialized value EXITs). Must stay equal
     * to `OpStreamProducer.VM_ACQUISITION_CALLEES`, the producer half that emits the specialized op-14 ids;
     * `OpStreamProducerCuratedValueExitParityTest` fails on drift. An entry the producer never emits is a
     * spare id (dead code), the safe direction; the reverse would be a stream rejected at install.
     */
    private val VM_ACQUISITION_CALLEES: Set<Pair<String, String>> = setOf(
      "dev.zacsweers.metrox.viewmodel" to "metroViewModel",
      "dev.zacsweers.metrox.viewmodel" to "assistedMetroViewModel",
      "androidx.lifecycle.viewmodel.compose" to "viewModel",
      "org.koin.compose.viewmodel" to "koinViewModel",
      "androidx.hilt.navigation.compose" to "hiltViewModel",
      "androidx.hilt.lifecycle.viewmodel.compose" to "hiltViewModel",
    )
    internal const val REG_LAMBDA: String = "lambda"

    // ── Auto-registration constants, mirrored in `OpStreamProducer` (parity contract).

    /**
     * Cap for sentinel-masked omission, mirroring the producer's `MAX_SENTINEL_MASKABLE_DEFAULTED`: masked
     * ladder branches are generated only when the callee's defaulted-parameter count is at most this (at
     * most 2^(cap-1) leaves per arity branch).
     */
    private const val MAX_SENTINEL_MASKABLE_DEFAULTED: Int = 4

    /**
     * Registration cap over all auto op-13 entries (factories, singletons, objects, enum entries, and the
     * omitted-slot shapes, which are taken last and so dropped first). A skipped candidate's stream is
     * rejected at install (the installed body is kept), never a wrong call.
     */
    private const val AUTO_REGISTRATION_CAP: Int = 500

    /** Name prefix of the per-file registration function (its file's salt follows); `$` keeps it out of source. */
    private const val FILE_PRIVATES_FN_PREFIX: String = "hotSwanFilePrivates\$"

    /**
     * Defensive bound on the enclosing-declaration walk in [isAutoVisible]. Real nesting is 1 to 3 deep;
     * the cap only stops a malformed cyclic parent chain from spinning. Mirrored by
     * `OpStreamProducer.MAX_VISIBILITY_CHAIN_HOPS`.
     */
    private const val MAX_VISIBILITY_CHAIN_HOPS: Int = 64

    /**
     * Registration cap for baseline lambdas (a separate registry and budget from [AUTO_REGISTRATION_CAP]).
     * Lambdas are everywhere in Compose bodies, but each registration is a small `{ _ -> <lambda> }`
     * factory; a skipped candidate's stream is rejected at install (baseline kept).
     */
    private const val LAMBDA_REGISTRATION_CAP: Int = 500

    /** Compose stability markers (function and return-class admission), mirrored by the producer. */
    private const val STABLE_FQN: String = "androidx.compose.runtime.Stable"
    private const val IMMUTABLE_FQN: String = "androidx.compose.runtime.Immutable"

    /** Depth bound of the transitive supertype-marker walk (mirrored by the producer). */
    private const val MAX_STABLE_SUPERTYPE_WALK: Int = 5

    /** The K2 composable-function-kind prefix (an unlowered JVM-jar parameter shape), excluded. */
    private const val COMPOSABLE_FUNCTION_FQN_PREFIX: String =
      "androidx.compose.runtime.internal.ComposableFunction"

    /** Stdlib return types treated as stable (mirrored by the producer). */
    private val STDLIB_STABLE_RETURN_FQNS: Set<String> = setOf(
      "kotlin.String", "kotlin.Int", "kotlin.Long", "kotlin.Float", "kotlin.Double", "kotlin.Boolean",
      "kotlin.Char", "kotlin.Short", "kotlin.Byte", "kotlin.Pair", "kotlin.Triple",
      "kotlin.collections.List", "kotlin.collections.Set", "kotlin.collections.Map",
      // kotlin.ranges: deeply immutable value carriers; the producer mirror carries the same three.
      "kotlin.ranges.IntRange", "kotlin.ranges.LongRange", "kotlin.ranges.CharRange",
      // compose-ui geometry and unit types; the producer mirror carries the same four.
      "androidx.compose.ui.geometry.Offset", "androidx.compose.ui.geometry.Size",
      "androidx.compose.ui.unit.IntOffset", "androidx.compose.ui.unit.IntSize",
    )
    private const val KOTLINX_IMMUTABLE_PKG_PREFIX: String = "kotlinx.collections.immutable."

    /**
     * Curated reactive-source return types that widen auto-factory return admission to view-model getters
     * (`vm.uiState(): StateFlow<T>`). Mirrored in `OpStreamProducer.REACTIVE_SOURCE_RETURN_FQNS`, which
     * documents why this is sound; a curated type set on purpose, not a general mechanism.
     */
    private val REACTIVE_SOURCE_RETURN_FQNS: Set<String> = setOf(
      "kotlinx.coroutines.flow.Flow",
      "kotlinx.coroutines.flow.StateFlow",
      "kotlinx.coroutines.flow.SharedFlow",
      "com.arkivanov.decompose.value.Value",
    )
  }
}
