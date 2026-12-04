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

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrVarargElement
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrClassReferenceImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetObjectValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.isNullable
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.types.isString
import org.jetbrains.kotlin.ir.types.starProjectedType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.companionObject
import org.jetbrains.kotlin.ir.util.getPackageFragment
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Lets plain, serializable `remember` survive a Kotlin/Native warm-restart reload without app changes.
 *
 * Rewrites `remember { calc }` to `rememberSaveable(inputs = <the remember's keys>, init = calc)`, but only when the
 * remembered type is a conservatively safe saveable ([isPromotableSaveableType]); anything else stays a plain
 * `remember` and re-runs its `init` after a warm restart (a reset, never a crash). Types the codec cannot encode as is
 * get a dedicated HotSwan `Saver`, built at compile time because Kotlin/Native has no reflection:
 *  - snapshot collections (`mutableStateListOf` / `mutableStateMapOf`): [buildSaverCall];
 *  - enums and `MutableState<enum>`, reduced to the constant's `name`: [buildEnumSaverCall];
 *  - `Set<enum>` and `MutableState<Set<enum>>`, reduced to a list of names: [buildEnumSetSaverCall];
 *  - `@Serializable` types, encoded to JSON with the generated `T.serializer()`: [buildSerializableSaverCall].
 * Every `remember` overload is handled, and spread keys (`remember(*arr) { ... }`) stay spreads in `inputs`.
 *
 * `remember` and `rememberSaveable` share the trailing `() -> T` lambda type, so the lambda moves unchanged. `saver`
 * and `key` are left as null argument slots, exactly what the K2 frontend emits for a user-written
 * `rememberSaveable { ... }`, so the pass must run before Compose's IR lowering (the Gradle `-Xcompiler-plugin-order`
 * wiring). Refused calls are reported once per module (see `reportRefusals`): an unpromoted `remember` never registers
 * with the `SaveableStateRegistry`, so no runtime diagnostic can see it.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
@Suppress("DEPRECATION_ERROR", "DEPRECATION")
public class RememberSaveablePromoter(
  private val pluginContext: IrPluginContext,
  /**
   * Kill switch for typed state (`hotswanIosTypedState=false`): `false` omits the type fingerprint input and key. Saved
   * values have the same form either way, so flipping it only changes keys: a state resets once, it is never cast.
   */
  private val typedState: Boolean = true,
  /** Where the module's promotion summary is reported. */
  private val messageCollector: MessageCollector,
) : IrElementTransformerVoid() {

  private companion object {
    private const val COMPOSE_RUNTIME_PACKAGE = "androidx.compose.runtime"
    private const val COMPOSE_SAVEABLE_PACKAGE = "androidx.compose.runtime.saveable"
    private const val HOTSWAN_IOS_PACKAGE = "com.skydoves.compose.hotswan.ios"
    private val MUTABLE_STATE_FQ = FqName("androidx.compose.runtime.MutableState")
    private val SERIALIZABLE_FQ = FqName("kotlinx.serialization.Serializable")

    /**
     * The observable collections `mutableStateListOf` / `mutableStateMapOf` return. Not in [PROMOTABLE_COLLECTION_FQS]:
     * `autoSaver` would restore a plain `ArrayList`/`HashMap` (a ClassCastException), so they get a dedicated `Saver`.
     */
    private val SNAPSHOT_STATE_LIST_FQ = FqName("androidx.compose.runtime.snapshots.SnapshotStateList")
    private val SNAPSHOT_STATE_MAP_FQ = FqName("androidx.compose.runtime.snapshots.SnapshotStateMap")

    /** Kotlin collection interfaces whose element types decide promotability (recursing on type arguments). */
    private val PROMOTABLE_COLLECTION_FQS: Set<String> = setOf(
      "kotlin.collections.List",
      "kotlin.collections.MutableList",
      "kotlin.collections.Set",
      "kotlin.collections.MutableSet",
      "kotlin.collections.Map",
      "kotlin.collections.MutableMap",
      "kotlin.collections.Collection",
      "kotlin.collections.MutableCollection",
    )

    /**
     * Only the invariant read-only `Set`, not `MutableSet`: `hotswanEnumSetSaver` is a `Saver<Set<E>, Any>` and `Saver`'s
     * first type parameter is invariant, so it fits `rememberSaveable`'s `saver` slot only when `T` is exactly `Set<E>`.
     */
    private const val SET_FQ = "kotlin.collections.Set"

    /** Bounds the recursion over nested generic type arguments against pathological input. */
    private const val MAX_TYPE_DEPTH = 16

    /** Caps on the refusal report, so one module cannot bury a build log. See `reportRefusals`. */
    private const val MAX_REPORTED_REFUSALS = 10
    private const val MAX_HISTOGRAM_ENTRIES = 8
  }

  /** Which snapshot-collection `Saver` a promoted `remember` needs; `null` when it is not a snapshot collection. */
  private enum class SnapshotCollectionKind { LIST, MAP }

  /**
   * Which call shape [visitCall] matched.
   *
   * [PLAIN_REMEMBER] has no save path at all, so any promotion is a gain. [DEFAULT_SAVER_SAVEABLE] is a user-written
   * `rememberSaveable` on the default `autoSaver()`, which hands the value to [HotSwanStateCodec] as is; the codec has no
   * enum, `@Serializable` or snapshot-collection leaf and cannot rebuild an enum constant (Kotlin/Native cannot recover
   * its class at runtime), so the slot would reset on every warm restart. It is rewritten only when its type needs a
   * dedicated saver: otherwise re-targeting the call would move its `currentCompositeKeyHashCode` for no gain.
   */
  private enum class RememberShape { PLAIN_REMEMBER, DEFAULT_SAVER_SAVEABLE }

  /**
   * The general `rememberSaveable(vararg inputs, saver = autoSaver(), key = null, init)` overload; `null` (pass inert)
   * when `compose-runtime-saveable` is not on the classpath. Two overloads match the parameter filter, and only this one
   * can carry an explicit user `key`, so the choice must not depend on `referenceFunctions`' iteration order (see
   * [preferredRememberSaveableOverload]).
   */
  private val rememberSaveableSymbol: IrSimpleFunctionSymbol? = run {
    val callableId = CallableId(
      packageName = FqName(COMPOSE_SAVEABLE_PACKAGE),
      callableName = Name.identifier("rememberSaveable"),
    )
    val candidates = pluginContext.referenceFunctions(callableId).filter { sym ->
      val params = sym.owner.parameters
      params.any { it.varargElementType != null } &&
        params.any { it.name.asString() == "saver" } &&
        params.any { it.name.asString() == "init" }
    }.toList()
    val signatures = candidates.map { sym -> sym.owner.parameters.map { it.name.asString() } }
    preferredRememberSaveableOverload(signatures)?.let { candidates[it] }
  }

  /** The `Saver` class, the type of an injected `saver` argument; `null` disables the dedicated savers. */
  private val saverClassSymbol: IrClassSymbol? = pluginContext.referenceClass(
    ClassId(FqName(COMPOSE_SAVEABLE_PACKAGE), Name.identifier("Saver")),
  )

  /** HotSwan's snapshot-collection `Saver` factories from `hotswan-ios`; `null` keeps a plain `remember`. */
  private val snapshotStateListSaverSymbol: IrSimpleFunctionSymbol? =
    resolveHotswanSaver("hotswanSnapshotStateListSaver")
  private val snapshotStateMapSaverSymbol: IrSimpleFunctionSymbol? =
    resolveHotswanSaver("hotswanSnapshotStateMapSaver")

  /** HotSwan's `@Serializable` `Saver` factories (JSON via a `KSerializer<T>`); `null` keeps a plain `remember`. */
  private val serializableSaverSymbol: IrSimpleFunctionSymbol? =
    resolveHotswanSaver("hotswanSerializableSaver")
  private val serializableStateSaverSymbol: IrSimpleFunctionSymbol? =
    resolveHotswanSaver("hotswanSerializableStateSaver")

  /** HotSwan's enum `Saver` factories (reduce to the constant's `name`); `null` keeps a plain `remember`. */
  private val enumSaverSymbol: IrSimpleFunctionSymbol? =
    resolveHotswanSaver("hotswanEnumSaver")
  private val enumStateSaverSymbol: IrSimpleFunctionSymbol? =
    resolveHotswanSaver("hotswanEnumStateSaver")

  /** HotSwan's `Set<enum>` `Saver` factories (a list of names, restored as a `LinkedHashSet`); `null` keeps a plain `remember`. */
  private val enumSetSaverSymbol: IrSimpleFunctionSymbol? =
    resolveHotswanSaver("hotswanEnumSetSaver")
  private val enumSetStateSaverSymbol: IrSimpleFunctionSymbol? =
    resolveHotswanSaver("hotswanEnumSetStateSaver")

  /** The runtime's `hotswanStateKey(ordinal, fp)` ([stateKeyCall]); `null` on a runtime without it. */
  private val stateKeySymbol: IrSimpleFunctionSymbol? =
    resolveHotswanSaver("hotswanStateKey")

  private fun resolveHotswanSaver(name: String): IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(
      CallableId(FqName(HOTSWAN_IOS_PACKAGE), Name.identifier(name)),
    ).firstOrNull()

  // Refusal tracking for [reportRefusals]: `IrElementTransformerVoid` has no ancestor context, so the walk keeps the
  // file and enclosing declaration.

  private var currentFile: IrFile? = null
  private var currentScope: String = "<file>"

  /** How many keyed calls this pass has written in the function being walked ([stateKeyCall]). */
  private var keyedCalls: Int = 0
  private val refusals = ArrayList<PromoteRefusal>()
  private var promotedCount: Int = 0

  override fun visitModuleFragment(declaration: IrModuleFragment): IrModuleFragment {
    val result = super.visitModuleFragment(declaration)
    reportRefusals()
    return result
  }

  override fun visitFile(declaration: IrFile): IrFile {
    val previous = currentFile
    currentFile = declaration
    val result = super.visitFile(declaration)
    currentFile = previous
    return result
  }

  override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
    val previous = currentScope
    val previousKeyed = keyedCalls
    currentScope = declaration.name.asString()
    keyedCalls = 0
    val result = super.visitSimpleFunction(declaration)
    currentScope = previous
    keyedCalls = previousKeyed
    return result
  }

  override fun visitCall(expression: IrCall): IrExpression {
    // Transform children first (so nested `remember`s are promoted too), then decide about this call.
    val call = super.visitCall(expression) as IrCall
    val saveableSymbol = rememberSaveableSymbol ?: return call
    val shape = rememberShape(call) ?: return call
    // `call.type` is the remember's `T`; rememberSaveable requires `T : Any`, so a nullable remember is never promoted.
    if (call.type.isNullable()) return noteRefused(call, shape)

    // Route by value type: snapshot collections, enums, `Set<enum>` and `@Serializable` values get a dedicated Saver;
    // primitives, String and collections of those use autoSaver (the default `saver` slot), for PLAIN_REMEMBER only, since
    // a DEFAULT_SAVER_SAVEABLE already has it; anything else stays as written.
    val saverArg: IrExpression? = when (snapshotCollectionKind(call.type)) {
      SnapshotCollectionKind.LIST ->
        buildSaverCall(snapshotStateListSaverSymbol, call.type) ?: return noteRefused(call, shape)
      SnapshotCollectionKind.MAP ->
        buildSaverCall(snapshotStateMapSaverSymbol, call.type) ?: return noteRefused(call, shape)
      null -> {
        // If `E.values()` or `T.serializer()` cannot be resolved the builders return null, and [isPromotableSaveableType]
        // rejects those types, so the call stays a plain `remember` rather than an autoSaver promotion the codec drops.
        val dedicatedSaver = buildEnumSaverCall(call.type)
          ?: buildEnumSetSaverCall(call.type)
          ?: buildSerializableSaverCall(call.type)
        when {
          dedicatedSaver != null -> dedicatedSaver
          // Already on autoSaver: re-targeting would change nothing but move the save key (the overloads delegate
          // through one another, so swapping the callee changes the group nesting).
          shape == RememberShape.DEFAULT_SAVER_SAVEABLE -> return call
          isPromotableSaveableType(call.type) -> null
          else -> return noteRefused(call, shape)
        }
      }
    }
    val promoted = promote(call, saveableSymbol, saverArg)
    // `promote` refuses a shape it cannot rewrite (no trailing lambda, or a user `key` the overload cannot carry).
    if (promoted == null) return noteRefused(call, shape)
    // Counted for PLAIN_REMEMBER only: the same population [noteRefused] records.
    if (shape == RememberShape.PLAIN_REMEMBER) promotedCount++
    return promoted
  }

  /**
   * Records that [call] was left as written and returns it. Only a plain `remember` is recorded: it emits no save code, so
   * its loss is invisible on the device. A [RememberShape.DEFAULT_SAVER_SAVEABLE] does register, and the codec's drop
   * tally reports it at runtime.
   */
  private fun noteRefused(call: IrCall, shape: RememberShape): IrCall {
    if (shape != RememberShape.PLAIN_REMEMBER) return call
    val entry = runCatching { currentFile?.fileEntry }.getOrNull()
    refusals += PromoteRefusal(
      file = entry?.name?.substringAfterLast('/') ?: "<unknown>",
      // `getLineNumber` is 0-based; a bad offset degrades to 0 rather than failing the compile over a diagnostic.
      line = entry?.let { runCatching { it.getLineNumber(call.startOffset) + 1 }.getOrNull() } ?: 0,
      scope = currentScope,
      type = typeLabel(call.type),
      valueShaped = isValueShaped(call.type),
    )
    return call
  }

  /** Classifies [call] as a promotable shape, or `null`; see [defaultSaverSaveable] for which `rememberSaveable` qualifies. */
  private fun rememberShape(call: IrCall): RememberShape? {
    val owner = call.symbol.owner
    val pkg = owner.getPackageFragment().packageFqName.asString()
    return when (owner.name.asString()) {
      "remember" -> RememberShape.PLAIN_REMEMBER.takeIf { pkg == COMPOSE_RUNTIME_PACKAGE }
      "rememberSaveable" ->
        RememberShape.DEFAULT_SAVER_SAVEABLE.takeIf { pkg == COMPOSE_SAVEABLE_PACKAGE && defaultSaverSaveable(call) }
      else -> null
    }
  }

  /**
   * Whether [call] is a `rememberSaveable` on the default `autoSaver()`, the only variant HotSwan may give another saver
   * (overloads of compose-runtime-saveable 1.11.0):
   *
   * | overload | verdict |
   * |---|---|
   * | `(vararg inputs, init)`, forwards `autoSaver()` | eligible |
   * | `(vararg inputs, saver = autoSaver(), key = null, init)` with `saver` omitted | eligible |
   * | `(vararg inputs, saver, init)` | not eligible |
   * | `(vararg inputs, stateSaver, [key,] init)` | not eligible |
   *
   * A user-supplied `Saver` defines the slot's save contract, and restoring a value through another one is worse than a
   * reset. `stateSaver` has no default, so its overloads are excluded by the parameter's presence, not a null argument.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun defaultSaverSaveable(call: IrCall): Boolean {
    val params = call.symbol.owner.parameters
    if (params.any { it.name.asString() == "stateSaver" }) return false
    val saverIndex = params.indexOfFirst { it.name.asString() == "saver" }
    return saverIndex < 0 || call.arguments[saverIndex] == null
  }

  /**
   * Builds `rememberSaveable(inputs = <keys>, [saver = saverArg], init = <calc>)`, or returns `null` (keep the original
   * `remember`) for an unexpected shape. A `null` [saverArg] keeps the `autoSaver()` default.
   */
  private fun promote(
    remember: IrCall,
    saveableSymbol: IrSimpleFunctionSymbol,
    saverArg: IrExpression?,
  ): IrExpression? {
    val rememberParams = remember.symbol.owner.parameters
    if (rememberParams.isEmpty()) return null
    // The trailing `calculation` is the last parameter in every `remember` overload; the rest are keys.
    val calcIndex = rememberParams.lastIndex
    val calcArg = remember.arguments[calcIndex] ?: return null

    // The keys of every overload become `inputs`; vararg elements are copied as `IrVarargElement`s so spreads survive.
    // A `rememberSaveable` source also has `saver` (null here) and `key` (the user's save key) before `init`; neither is
    // an input.
    val inputElements = ArrayList<IrVarargElement>()
    for (i in 0 until calcIndex) {
      val paramName = rememberParams[i].name.asString()
      if (paramName == "saver" || paramName == "key") continue
      when (val keyArg = remember.arguments[i]) {
        null -> Unit
        is IrVararg -> keyArg.elements.forEach { inputElements.add(it) }
        else -> inputElements.add(keyArg)
      }
    }
    val sourceKeyIndex = rememberParams.indexOfFirst { it.name.asString() == "key" }
    val sourceKeyArg = if (sourceKeyIndex in 0 until calcIndex) remember.arguments[sourceKeyIndex] else null

    val saveableParams = saveableSymbol.owner.parameters
    val inputsIndex = saveableParams.indexOfFirst { it.varargElementType != null }
    val initIndex = saveableParams.indexOfFirst { it.name.asString() == "init" }
    if (inputsIndex < 0 || initIndex < 0) return null
    val saverIndex = saveableParams.indexOfFirst { it.name.asString() == "saver" }
    val keyIndex = saveableParams.indexOfFirst { it.name.asString() == "key" }
    // A user `key` is the saved-state key; re-targeting onto an overload without one would silently move the slot, so
    // the call stays as written.
    if (sourceKeyArg != null && keyIndex < 0) return null

    // The remembered type joins both identities, so a type change at the same place starts fresh instead of being handed
    // the old value: as an input (a holder whose inputs change re-initializes) and in the key (a restore under another
    // type finds nothing). The saved value keeps its form, since a tag would break readers that do not know it. A source
    // key is the user's chosen identity and stays as written.
    val fp = StateTypeFingerprint.of(remember.type)
    val stateKey = stateKeySymbol?.takeIf { typedState && sourceKeyArg == null && keyIndex >= 0 }
      ?.let { stateKeyCall(it, remember, fp) }
    if (stateKey != null) {
      inputElements.add(IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.intType, fp))
    }

    val anyNullableType = pluginContext.irBuiltIns.anyNType
    val inputsVararg = IrVarargImpl(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      type = pluginContext.irBuiltIns.arrayClass.typeWith(anyNullableType),
      varargElementType = anyNullableType,
    ).apply { elements.addAll(inputElements) }

    return IrCallImpl.fromSymbolOwner(remember.startOffset, remember.endOffset, saveableSymbol).apply {
      // Keep the original remember's substituted result type, so the surrounding type-checked code (for example a `by`
      // delegate reading `.value`) still sees `MutableState<Int>`/`Int`.
      type = remember.type
      typeArguments[0] = remember.type
      arguments[inputsIndex] = inputsVararg
      arguments[initIndex] = calcArg
      // `saver`: the dedicated HotSwan Saver when provided, else null for its declared `autoSaver()` default (as in a
      // user-written `rememberSaveable { ... }`). `key`: null (the positional default) unless the source call carried an
      // explicit one, which is forwarded unchanged so the slot keeps the identity the user chose.
      if (saverArg != null && saverIndex >= 0) arguments[saverIndex] = saverArg
      if (sourceKeyArg != null) arguments[keyIndex] = sourceKeyArg
      if (stateKey != null) arguments[keyIndex] = stateKey
    }
  }

  /**
   * `hotswanStateKey(<ordinal>, <fp>)`: the caller's composite key hash, this call's ordinal among the keyed calls in the
   * function, and the type [fp]. The ordinal keeps same-type siblings apart (under one key they restore in FIFO order). The
   * constants carry no source offset, so the literal pass never takes them for user literals.
   */
  private fun stateKeyCall(symbol: IrSimpleFunctionSymbol, remember: IrCall, fp: Int): IrExpression? {
    val regular = symbol.owner.parameters.withIndex().filter { it.value.kind == IrParameterKind.Regular }.map { it.index }
    if (regular.size != 2 || symbol.owner.typeParameters.isNotEmpty()) return null
    val intType = pluginContext.irBuiltIns.intType
    return IrCallImpl.fromSymbolOwner(remember.startOffset, remember.endOffset, symbol).apply {
      type = pluginContext.irBuiltIns.stringType
      arguments[regular[0]] = IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, intType, keyedCalls++)
      arguments[regular[1]] = IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, intType, fp)
    }
  }

  /**
   * [SnapshotCollectionKind] for a `SnapshotStateList`/`SnapshotStateMap` whose type arguments are all promotable, else
   * `null`. Only at the top level: the codec decodes nested collections as plain `ArrayList`/`HashMap`.
   */
  private fun snapshotCollectionKind(type: IrType): SnapshotCollectionKind? {
    val simple = type as? IrSimpleType ?: return null
    val owner = (simple.classifier as? IrClassSymbol)?.owner ?: return null
    val kind = when (owner.kotlinFqName) {
      SNAPSHOT_STATE_LIST_FQ -> SnapshotCollectionKind.LIST
      SNAPSHOT_STATE_MAP_FQ -> SnapshotCollectionKind.MAP
      else -> return null
    }
    val argsPromotable = simple.promotableTypeArguments(depth = 0) { it.isNotEmpty() && it.all { a -> a } }
    return if (argsPromotable) kind else null
  }

  /**
   * Builds `<hotswanSaver>(<element-type witnesses>)` typed `Saver<collectionType, Any>`, or `null` (plain `remember`)
   * when a symbol, a concrete type argument or a witness is missing.
   *
   * The `KClass` witnesses guard against type skew: an edit from `mutableStateListOf<String>()` to `<Int>()` keeps the
   * same positional slot key, and an erased `restore` would plant the old `List<String>` (or silently mis-key a map).
   * The saver checks each element with `KClass.isInstance` and resets the slot on a mismatch.
   */
  private fun buildSaverCall(symbol: IrSimpleFunctionSymbol?, collectionType: IrType): IrExpression? {
    if (symbol == null) return null
    val saverClass = saverClassSymbol ?: return null
    val simple = collectionType as? IrSimpleType ?: return null
    val elementTypes = simple.arguments.map { (it as? IrTypeProjection)?.type ?: return null }
    // The factory's type-parameter count must match the collection's element types (list 1, map 2); otherwise keep the
    // plain remember.
    if (elementTypes.size != symbol.owner.typeParameters.size) return null
    // One witness per element type, in declaration order (list: element; map: key, then value). A factory whose value
    // parameters do not line up is a hotswan-ios built from different sources than this pass, so keep the plain
    // `remember` rather than emit a malformed call.
    val witnessParamIndices = symbol.owner.parameters
      .withIndex()
      .filter { (_, param) -> param.kind == IrParameterKind.Regular }
      .map { (index, _) -> index }
    if (witnessParamIndices.size != elementTypes.size) return null
    val witnesses = elementTypes.map { buildClassWitness(it) ?: return null }

    val saverReturnType = saverClass.typeWith(collectionType, pluginContext.irBuiltIns.anyType)
    return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, symbol).apply {
      type = saverReturnType
      elementTypes.forEachIndexed { i, elementType -> typeArguments[i] = elementType }
      witnessParamIndices.forEachIndexed { i, paramIndex -> arguments[paramIndex] = witnesses[i] }
    }
  }

  /**
   * Builds `<type>::class` for [buildSaverCall], or `null` for a non-class or nullable type (`KClass.isInstance(null)` is
   * false, so a witness for a nullable element would reset legitimately stored nulls).
   */
  private fun buildClassWitness(type: IrType): IrExpression? {
    if (type.isNullable()) return null
    val classSymbol = (type as? IrSimpleType)?.classifier as? IrClassSymbol ?: return null
    // A class literal has no type arguments, so it is built on the star-projected type, as for a source `X::class`.
    val erased = classSymbol.starProjectedType
    return IrClassReferenceImpl(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      pluginContext.irBuiltIns.kClassClass.typeWith(erased),
      classSymbol,
      erased,
    )
  }

  /**
   * The `@Serializable` saver: `hotswanSerializableSaver<T>(T.serializer())`, or `hotswanSerializableStateSaver<T>` for a
   * `MutableState<T>`. `T.serializer()` is resolved at compile time ([buildSerializerCall]), since Kotlin/Native cannot
   * look serializers up at runtime. `null` for any other type or when a symbol is missing.
   */
  private fun buildSerializableSaverCall(type: IrType): IrExpression? {
    val simple = type as? IrSimpleType ?: return null
    val owner = (simple.classifier as? IrClassSymbol)?.owner ?: return null

    // `MutableState<@Serializable T>`: the saver's type argument is the inner `T` (what gets serialized); its
    // `Saver<..., Any>` operates on the whole `MutableState<T>` (the remembered `type`).
    if (owner.kotlinFqName == MUTABLE_STATE_FQ) {
      val innerType = (simple.arguments.singleOrNull() as? IrTypeProjection)?.type ?: return null
      val innerClass = (innerType as? IrSimpleType)?.classSymbolOrNull()?.owner ?: return null
      if (!innerClass.hasAnnotation(SERIALIZABLE_FQ)) return null
      val serializerCall = buildSerializerCall(innerClass) ?: return null
      return buildSerializableSaver(serializableStateSaverSymbol, innerType, type, serializerCall)
    }

    // Bare `@Serializable T`: hotswanSerializableSaver(T.serializer()).
    if (owner.hasAnnotation(SERIALIZABLE_FQ)) {
      val serializerCall = buildSerializerCall(owner) ?: return null
      return buildSerializableSaver(serializableSaverSymbol, type, type, serializerCall)
    }
    return null
  }

  /** Builds the serializable saver call typed `Saver<rememberedType, Any>`, or `null` when the factory shape differs. */
  private fun buildSerializableSaver(
    saverSymbol: IrSimpleFunctionSymbol?,
    saverTypeArg: IrType,
    rememberedType: IrType,
    serializerCall: IrExpression,
  ): IrExpression? {
    val symbol = saverSymbol ?: return null
    val saverClass = saverClassSymbol ?: return null
    val params = symbol.owner.parameters
    val serializerParamIndex = params.indexOfFirst { it.kind == IrParameterKind.Regular }
    // The factory must match what is built here: one type parameter (`<T>`) and one value parameter (the KSerializer);
    // otherwise keep the plain remember.
    if (serializerParamIndex < 0 || symbol.owner.typeParameters.size != 1) return null

    val saverReturnType = saverClass.typeWith(rememberedType, pluginContext.irBuiltIns.anyType)
    return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, symbol).apply {
      type = saverReturnType
      typeArguments[0] = saverTypeArg
      arguments[serializerParamIndex] = serializerCall
    }
  }

  /**
   * Builds `<class>.Companion.serializer()`. The serialization FIR extension declares the companion and `serializer()`
   * before any `IrGenerationExtension` runs, and this pass references only the symbol (the IR lowering fills the body),
   * so it resolves before Compose lowering on every backend. Only the parameterless overload is used, which excludes
   * generic `@Serializable` classes.
   */
  private fun buildSerializerCall(serializableClass: IrClass): IrExpression? {
    val companion = serializableClass.companionObject() ?: return null
    val serializerFn = companion.declarations
      .asSequence()
      .filterIsInstance<IrSimpleFunction>()
      .firstOrNull { fn ->
        fn.name.asString() == "serializer" &&
          fn.typeParameters.isEmpty() &&
          fn.parameters.none { it.kind == IrParameterKind.Regular }
      } ?: return null

    val companionSymbol = companion.symbol
    return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, serializerFn.symbol).apply {
      type = serializerFn.returnType
      // `serializer()` is a member of the companion object, so the dispatch receiver is that object instance.
      for ((index, param) in serializerFn.parameters.withIndex()) {
        if (param.kind == IrParameterKind.DispatchReceiver) {
          arguments[index] = IrGetObjectValueImpl(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, companionSymbol.defaultType, companionSymbol,
          )
        }
      }
    }
  }

  /**
   * The enum saver: `hotswanEnumSaver<E>(E.values())`, or `hotswanEnumStateSaver<E>` for a `MutableState<E>`. `E.values()`
   * is resolved at compile time ([buildEnumValuesCall]); the saver stores the constant's `name` and restores it by name.
   * `null` for any other type or when a symbol is missing.
   */
  private fun buildEnumSaverCall(type: IrType): IrExpression? {
    val simple = type as? IrSimpleType ?: return null
    val owner = (simple.classifier as? IrClassSymbol)?.owner ?: return null

    // `MutableState<E enum>`: the saver's type argument is the inner enum `E`; its `Saver<..., Any>` operates on the
    // whole `MutableState<E>` (the remembered `type`).
    if (owner.kotlinFqName == MUTABLE_STATE_FQ) {
      val innerType = (simple.arguments.singleOrNull() as? IrTypeProjection)?.type ?: return null
      // A nullable inner (`MutableState<E?>`) cannot feed the `E : Enum<E>`-bounded saver: its `<E>` and the invariant
      // `Array<E>` from `values()` are non-null, so leave a plain `remember` rather than emit an ill-typed call.
      if (innerType.isNullable()) return null
      val innerClass = (innerType as? IrSimpleType)?.classSymbolOrNull()?.owner ?: return null
      if (innerClass.kind != ClassKind.ENUM_CLASS) return null
      val valuesCall = buildEnumValuesCall(innerClass) ?: return null
      return buildEnumSaver(enumStateSaverSymbol, innerType, type, valuesCall)
    }

    // Bare `E enum`: hotswanEnumSaver(E.values()).
    if (owner.kind == ClassKind.ENUM_CLASS) {
      val valuesCall = buildEnumValuesCall(owner) ?: return null
      return buildEnumSaver(enumSaverSymbol, type, type, valuesCall)
    }
    return null
  }

  /** Builds the enum saver call typed `Saver<rememberedType, Any>`, or `null` when the factory shape differs. */
  private fun buildEnumSaver(
    saverSymbol: IrSimpleFunctionSymbol?,
    saverTypeArg: IrType,
    rememberedType: IrType,
    valuesCall: IrExpression,
  ): IrExpression? {
    val symbol = saverSymbol ?: return null
    val saverClass = saverClassSymbol ?: return null
    val params = symbol.owner.parameters
    val valuesParamIndex = params.indexOfFirst { it.kind == IrParameterKind.Regular }
    // The factory must match what is built here: one type parameter (`<E>`) and one value parameter (the values array);
    // otherwise keep the plain remember.
    if (valuesParamIndex < 0 || symbol.owner.typeParameters.size != 1) return null

    val saverReturnType = saverClass.typeWith(rememberedType, pluginContext.irBuiltIns.anyType)
    return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, symbol).apply {
      type = saverReturnType
      typeArguments[0] = saverTypeArg
      arguments[valuesParamIndex] = valuesCall
    }
  }

  /**
   * The `Set<enum>` saver: `hotswanEnumSetSaver<E>(E.values())`, or `hotswanEnumSetStateSaver<E>` for a
   * `MutableState<Set<E>>`, storing a `List<String>` of names. `null` for any other type, a nullable element, or a
   * missing symbol.
   */
  private fun buildEnumSetSaverCall(type: IrType): IrExpression? {
    val simple = type as? IrSimpleType ?: return null
    val owner = (simple.classifier as? IrClassSymbol)?.owner ?: return null

    // `MutableState<Set<E enum>>`: the saver's type argument is the element enum `E`; its `Saver<..., Any>` operates on
    // the whole `MutableState<Set<E>>`.
    if (owner.kotlinFqName == MUTABLE_STATE_FQ) {
      val innerType = (simple.arguments.singleOrNull() as? IrTypeProjection)?.type ?: return null
      // A nullable inner (`MutableState<Set<E>?>`) cannot feed the `Set<E>`-typed saver.
      if (innerType.isNullable()) return null
      val element = enumSetElement(innerType) ?: return null
      val valuesCall = buildEnumValuesCall(element.enumClass) ?: return null
      return buildEnumSaver(enumSetStateSaverSymbol, element.enumType, type, valuesCall)
    }

    // Bare `Set<E enum>`: hotswanEnumSetSaver(E.values()).
    val element = enumSetElement(type) ?: return null
    val valuesCall = buildEnumValuesCall(element.enumClass) ?: return null
    return buildEnumSaver(enumSetSaverSymbol, element.enumType, type, valuesCall)
  }

  /** The non-nullable enum element of a read-only `Set<E>` ([SET_FQ]), or `null`. */
  private fun enumSetElement(type: IrType): EnumElement? {
    val simple = type as? IrSimpleType ?: return null
    val owner = (simple.classifier as? IrClassSymbol)?.owner ?: return null
    if (owner.kotlinFqName.asString() != SET_FQ) return null
    val elementType = (simple.arguments.singleOrNull() as? IrTypeProjection)?.type ?: return null
    if (elementType.isNullable()) return null
    val elementClass = (elementType as? IrSimpleType)?.classSymbolOrNull()?.owner ?: return null
    if (elementClass.kind != ClassKind.ENUM_CLASS) return null
    return EnumElement(elementType, elementClass)
  }

  /** The enum element of a promotable `Set<enum>`: its [IrType] plus the [IrClass] for `values()`. */
  private class EnumElement(val enumType: IrType, val enumClass: IrClass)

  /**
   * Builds `<enum class>.values()`. The synthetic accessor exists in IR right after FIR2IR on every backend, so the symbol
   * can be referenced before a later lowering fills its body. `null` when no parameterless `values()` exists.
   */
  private fun buildEnumValuesCall(enumClass: IrClass): IrExpression? {
    val valuesFn = enumClass.declarations
      .asSequence()
      .filterIsInstance<IrSimpleFunction>()
      .firstOrNull { fn ->
        fn.name.asString() == "values" &&
          fn.typeParameters.isEmpty() &&
          fn.parameters.isEmpty()
      } ?: return null

    return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, valuesFn.symbol).apply {
      type = valuesFn.returnType
    }
  }

  /** The [IrClassSymbol] of a simple type's classifier, or `null` if it is not a class. */
  private fun IrSimpleType.classSymbolOrNull(): IrClassSymbol? = classifier as? IrClassSymbol

  /**
   * Conservative allowlist for an `autoSaver` promotion: primitives, `String`, `MutableState<T>` and the `kotlin.collections`
   * interfaces, recursively over promotable type arguments. Compose's `canBeSaved` and the codec are the backstop, so a
   * false positive only resets.
   *
   * Enums and `@Serializable` types are deliberately absent: `autoSaver` would hand them to the codec, which drops them.
   * They are promoted by their dedicated savers, which run before this check, so collections of them (no per-element
   * saver) stay plain `remember`s. The exception is a top-level `Set<enum>`, handled by [buildEnumSetSaverCall].
   */
  internal fun isPromotableSaveableType(type: IrType, depth: Int = 0): Boolean {
    if (depth > MAX_TYPE_DEPTH) return false
    if (type.isPrimitiveType() || type.isString()) return true

    val simple = type as? IrSimpleType ?: return false
    val classSymbol = simple.classifier as? IrClassSymbol ?: return false
    val owner = classSymbol.owner
    val fqName = owner.kotlinFqName

    // `enum` is not accepted here (see the KDoc): it is promoted by [buildEnumSaverCall], which runs before this
    // predicate, so `MutableState<enum>` is still promoted while `List<enum>` and `Map<*, enum>` are not.

    // MutableState<T>: promotable when the inner value is.
    if (fqName == MUTABLE_STATE_FQ) {
      return simple.promotableTypeArguments(depth) { it.isNotEmpty() && it.all { arg -> arg } }
    }
    // List/Set/Map/Collection of promotable element types (Map recurses on both key and value).
    if (fqName.asString() in PROMOTABLE_COLLECTION_FQS) {
      return simple.promotableTypeArguments(depth) { it.isNotEmpty() && it.all { arg -> arg } }
    }
    return false
  }

  /** Recurse into [this]'s generic arguments; a star projection is treated as non-promotable. */
  private inline fun IrSimpleType.promotableTypeArguments(
    depth: Int,
    reduce: (List<Boolean>) -> Boolean,
  ): Boolean {
    val results = arguments.map { arg ->
      val argType = (arg as? IrTypeProjection)?.type ?: return false
      isPromotableSaveableType(argType, depth + 1)
    }
    return reduce(results)
  }

  // ── refusal report ───────────────────────────────────────────────────────────────────────────────

  /**
   * Whether [type] is something Kotlin itself marks as a value (a `value class`, `data class` or `enum`), possibly inside a
   * `MutableState` or collection. Refusing a live handle (`CoroutineScope`, `FocusRequester`, `Animatable`) is expected;
   * refusing value state means the user's state silently resets, so only those refusals warn.
   */
  private fun isValueShaped(type: IrType, depth: Int = 0): Boolean {
    if (depth > MAX_TYPE_DEPTH) return false
    val simple = type as? IrSimpleType ?: return false
    val owner = (simple.classifier as? IrClassSymbol)?.owner ?: return false
    if (owner.isValue || owner.isData || owner.kind == ClassKind.ENUM_CLASS) return true
    val fqName = owner.kotlinFqName
    val isWrapper = fqName == MUTABLE_STATE_FQ ||
      fqName == SNAPSHOT_STATE_LIST_FQ ||
      fqName == SNAPSHOT_STATE_MAP_FQ ||
      fqName.asString() in PROMOTABLE_COLLECTION_FQS
    if (!isWrapper) return false
    return simple.arguments.any { arg ->
      (arg as? IrTypeProjection)?.type?.let { isValueShaped(it, depth + 1) } == true
    }
  }

  /** Short, source-shaped rendering of [type] for the report (`MutableState<Set<Dir>>`), never an fqName. */
  private fun typeLabel(type: IrType, depth: Int = 0): String {
    if (depth > MAX_TYPE_DEPTH) return "…"
    val simple = type as? IrSimpleType ?: return "?"
    val owner = (simple.classifier as? IrClassSymbol)?.owner ?: return "?"
    val name = owner.name.asString() + if (type.isNullable()) "?" else ""
    val args = simple.arguments.map { (it as? IrTypeProjection)?.type }
    if (args.isEmpty()) return name
    return name + args.joinToString(", ", "<", ">") { it?.let { a -> typeLabel(a, depth + 1) } ?: "*" }
  }

  /**
   * Reports the module's refusals: an INFO line with the promotion ratio and a type histogram whenever the module has a
   * plain `remember`, and one WARNING listing value-shaped refusals ([isValueShaped]), which have an actionable remedy.
   * Live handles stay at INFO so the warning keeps its meaning. Reported through the message collector (the Kotlin daemon
   * swallows plugin stdout), capped, deterministic, and never failing the build.
   */
  private fun reportRefusals() {
    val collected = refusals.toList()
    refusals.clear()
    val promoted = promotedCount
    promotedCount = 0
    // A module with no plain `remember` at all (`:core`, `:backend`, any non-UI module) has nothing to say and must not
    // add a line to every build's log.
    if (collected.isEmpty() && promoted == 0) return
    val collector = messageCollector

    val total = collected.size + promoted
    val byType = collected.groupingBy { it.type }.eachCount().entries
      .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    // The truncation is spelled out, so a capped list never reads as complete.
    val hidden = byType.size - MAX_HISTOGRAM_ENTRIES
    val histogram = byType.take(MAX_HISTOGRAM_ENTRIES).joinToString(", ") { "${it.key}=${it.value}" } +
      if (hidden > 0) ", +$hidden more type(s)" else ""
    runCatching {
      collector.report(
        CompilerMessageSeverity.INFO,
        "[HotSwan v2] rememberSaveable promote: $promoted/$total plain `remember`(s) promoted; " +
          "${collected.size} left as written and will RESET on an iOS warm restart" +
          (if (byType.isEmpty()) "" else " [$histogram]"),
      )
    }

    val surprising = collected.filter { it.valueShaped }
      .sortedWith(compareBy({ it.file }, { it.line }, { it.scope }, { it.type }))
    if (surprising.isEmpty()) return
    val detail = surprising.take(MAX_REPORTED_REFUSALS)
      .joinToString("\n") { "    ${it.file}:${it.line} ${it.scope} — remember<${it.type}>" }
    val more = surprising.size - MAX_REPORTED_REFUSALS
    runCatching {
      collector.report(
        CompilerMessageSeverity.WARNING,
        "[HotSwan v2] ${surprising.size} plain `remember`(s) hold VALUE state HotSwan cannot persist " +
          "across an iOS warm-restart reload — each one silently resets to its `init` on every reload, " +
          "with no signal on the device (a refused slot never reaches the save registry, so it appears " +
          "in neither the drop tally nor the drift report):\n$detail" +
          (if (more > 0) "\n    (+$more more)" else "") +
          "\n  Fix: mark the value `@Serializable` (HotSwan then promotes it automatically), or write " +
          "the slot as `rememberSaveable(saver = …)` with your own Saver. Leave it as-is only if losing " +
          "it on every reload is fine.",
      )
    }
  }
}

/**
 * One `remember` call site the promoter left as written.
 *
 * @property line 1-based source line, or 0 when the offset could not be resolved.
 * @property scope the enclosing declaration's name.
 * @property valueShaped whether the type is value state (see `isValueShaped`); decides WARNING vs INFO.
 */
internal data class PromoteRefusal(
  val file: String,
  val line: Int,
  val scope: String,
  val type: String,
  val valueShaped: Boolean,
)

/**
 * Picks the overload promoted calls are re-targeted onto from the candidates' parameter names, returning its index or
 * `null`. `referenceFunctions` has no defined order, and only `(vararg inputs, saver = autoSaver(), key = null, init)`
 * can carry an explicit user `key` (`promote` refuses to drop one), so the choice must be order-independent: prefer an
 * overload that declares `key` (a deserialized symbol does not expose defaults, so `key` stands in for "saver is
 * defaulted"), then more parameters, then the joined parameter names.
 */
internal fun preferredRememberSaveableOverload(candidateParameterNames: List<List<String>>): Int? =
  candidateParameterNames.indices.minWithOrNull(
    compareBy<Int> { if ("key" in candidateParameterNames[it]) 0 else 1 }
      .thenByDescending { candidateParameterNames[it].size }
      .thenBy { candidateParameterNames[it].joinToString(",") },
  )
