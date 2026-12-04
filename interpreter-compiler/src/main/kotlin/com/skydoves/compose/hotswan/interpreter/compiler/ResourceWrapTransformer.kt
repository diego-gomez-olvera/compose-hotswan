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
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetObjectValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * The resource counterpart of [LiteralWrapTransformer]: wraps `stringResource(R.string.X)`,
 * `integerResource`, `colorResource` and `dimensionResource` calls in `@Composable` code with
 * `Interpreter.resourceXxx("res:{type}:{name}", default = <originalCall>)`, so a `res/values` edit
 * can be pushed as a literal patch. The key must match the IDE's
 * `LiteralDiffAnalyzer.analyzeResourceXmlDiff`.
 *
 * `stringResource` with format arguments is not wrapped (the template would skip formatting), nor
 * is `painterResource` (a drawable cannot be patched as a value). `Color` and `Dp` cross through
 * Compose's own helpers (`toArgb()` / `Color(Int)`, `Dp.value` / `Dp(...)`), so the runtime stays
 * primitive-only; when a helper is missing that wrap is skipped. Gated by `literalPatching`, and
 * runs before `ClassSplitter.rewriteUserClassBodies` so siblings get the wrappers.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class ResourceWrapTransformer(
  private val pluginContext: IrPluginContext,
) : IrElementTransformerVoid() {

  // ── Resolved `Interpreter` runtime symbols ────────────────────────────────

  private val interpreterObject: IrClassSymbol? =
    pluginContext.referenceClass(INTERPRETER_OBJECT_CLASS_ID)

  private val resourceString: IrSimpleFunctionSymbol? = resolveInterpreter("resourceString")
  private val resourceInt: IrSimpleFunctionSymbol? = resolveInterpreter("resourceInt")
  private val resourceColor: IrSimpleFunctionSymbol? = resolveInterpreter("resourceColor")
  private val resourceDp: IrSimpleFunctionSymbol? = resolveInterpreter("resourceDp")

  private val available: Boolean =
    interpreterObject != null && resourceString != null && resourceInt != null

  private fun resolveInterpreter(name: String): IrSimpleFunctionSymbol? = pluginContext
    .referenceFunctions(CallableId(INTERPRETER_RUNTIME_PKG, FqName("Interpreter"), Name.identifier(name)))
    .firstOrNull()

  // ── Compose value-class helpers (null disables the color or dimen wrap) ──

  /**
   * Top-level `fun Color(@ColorInt color: Int): Color` in `androidx.compose.ui.graphics`, picked
   * from the overload set as the one with exactly one regular `Int` parameter.
   */
  private val composeColorFactoryInt: IrSimpleFunctionSymbol? = pluginContext
    .referenceFunctions(CallableId(COMPOSE_GRAPHICS_PKG, Name.identifier("Color")))
    .firstOrNull { sym ->
      val params = sym.owner.parameters.filter { it.kind == IrParameterKind.Regular }
      params.size == 1 && params[0].type.classFqName?.asString() == "kotlin.Int"
    }

  /** Top-level `fun Color.toArgb(): Int` in `androidx.compose.ui.graphics`. */
  private val composeColorToArgb: IrSimpleFunctionSymbol? = pluginContext
    .referenceFunctions(CallableId(COMPOSE_GRAPHICS_PKG, Name.identifier("toArgb")))
    .firstOrNull { sym ->
      val owner = sym.owner
      // An extension on `Color` with no regular parameters.
      owner.parameters.any {
        it.kind == IrParameterKind.ExtensionReceiver &&
          it.type.classFqName?.asString() == COMPOSE_COLOR_FQN
      } && owner.parameters.none { it.kind == IrParameterKind.Regular }
    }

  /** `value class Dp(val value: Float)` in `androidx.compose.ui.unit`. */
  private val composeDpClass: IrClassSymbol? =
    pluginContext.referenceClass(ClassId(COMPOSE_UNIT_PKG, Name.identifier("Dp")))

  /** Primary constructor `Dp.<init>(Float)`. */
  private val composeDpCtor: IrConstructorSymbol? =
    composeDpClass?.owner?.primaryConstructor?.symbol

  /**
   * The `Dp.getValue(): Float` getter, found by walking the class declarations
   * (`getPropertyGetter` is not available on `IrClassSymbol` here).
   */
  private val composeDpValueGetter: IrSimpleFunctionSymbol? = composeDpClass?.owner
    ?.declarations
    ?.asSequence()
    ?.filterIsInstance<IrSimpleFunction>()
    // Only the dispatch receiver.
    ?.firstOrNull { it.name.asString() == "getValue" && it.parameters.size == 1 }
    ?.symbol

  private val colorWrapAvailable: Boolean =
    resourceColor != null && composeColorFactoryInt != null && composeColorToArgb != null

  private val dimenWrapAvailable: Boolean =
    resourceDp != null && composeDpClass != null && composeDpCtor != null && composeDpValueGetter != null

  // ── Per-traversal state ───────────────────────────────────────────────────

  /** Are we currently inside the body of a `@Composable` function (or `@Composable` lambda)? */
  private var insideComposable: Boolean = false

  /**
   * Depth of `remember {}` / `cache {}` bodies, as in [LiteralWrapTransformer]. A cached value is
   * computed once and would never re-read an override, so resource calls inside one are left to the
   * Gradle reload path.
   */
  private var insideRememberInit: Int = 0

  // ── Stats ─────────────────────────────────────────────────────────────────

  var wrappedCalls: Int = 0
    private set

  fun transform(moduleFragment: IrModuleFragment) {
    if (!available) return
    moduleFragment.transform(this, null)
  }

  override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
    val wasInsideComposable = insideComposable
    insideComposable = wasInsideComposable || isComposableContext(declaration)
    val result = super.visitSimpleFunction(declaration)
    insideComposable = wasInsideComposable
    return result
  }

  override fun visitCall(expression: IrCall): IrExpression {
    val callee = expression.symbol.owner
    val isRememberLike = isRememberLikeCall(callee)
    if (isRememberLike) insideRememberInit++
    val descendedExpr: IrExpression = try {
      super.visitCall(expression)
    } finally {
      if (isRememberLike) insideRememberInit--
    }
    val descended = descendedExpr as? IrCall ?: return descendedExpr

    if (!available || !insideComposable || insideRememberInit > 0) return descended

    // `callee` is final after recursion (resource calls have nothing nested to rewrite), while
    // `descended` keeps the rewritten argument tree.
    val kind = resourceKindFor(callee) ?: return descended

    // Look the `id` parameter up by name: Compose also appends synthetic `$composer` and `$changed`
    // regular parameters, and the lookup should not depend on that layout.
    val idParamIndex = callee.parameters.indexOfFirst {
      it.kind == IrParameterKind.Regular && it.name.asString() == "id"
    }
    if (idParamIndex < 0) return descended
    val resIdArg = descended.arguments.getOrNull(idParamIndex)
    // The id must be a literal `R.<type>.<name>` field read, which is what gives a stable patch
    // key. Any other shape (computed Int, parameter, state) is a dynamic lookup the IDE could not
    // diff, so the call is left alone.
    val getField = resIdArg as? IrGetField ?: return descended
    val fieldOwner = getField.symbol.owner
    val parentClass = fieldOwner.parent as? IrClass ?: return descended
    val rClass = parentClass.parent as? IrClass ?: return descended
    if (rClass.name.asString() != "R") return descended

    val rType = parentClass.name.asString() // "string" / "integer" / "color" / "dimen"
    val resourceName = fieldOwner.name.asString()
    val key = "res:$rType:$resourceName"

    val wrapped = when (kind) {
      ResourceKind.STRING -> buildLookupCall(resourceString!!, key, descended)
      ResourceKind.INT -> buildLookupCall(resourceInt!!, key, descended)
      ResourceKind.COLOR -> buildColorWrap(key, descended) ?: return descended
      ResourceKind.DIMEN -> buildDimenWrap(key, descended) ?: return descended
    }
    wrappedCalls++
    return wrapped
  }

  /**
   * Classifies the callee as one of the four wrappable resource APIs, or null to leave it alone.
   *
   * After the Compose lowering `stringResource(Int)` has three regular parameters
   * (`id, $composer, $changed`), so the formatted overload `stringResource(Int, vararg Any)`, which
   * is unsafe to patch because the format arguments would not be re-applied, is told apart by the
   * presence of a vararg parameter.
   */
  private fun resourceKindFor(callee: IrSimpleFunction): ResourceKind? {
    val fqn = callee.fqNameWhenAvailable?.asString() ?: return null
    return when {
      callee.name.asString() == "stringResource" && fqn == COMPOSE_STRING_RESOURCE_FQN -> {
        // Only the overload without format arguments is safely patchable.
        if (callee.parameters.any { it.varargElementType != null }) null else ResourceKind.STRING
      }
      callee.name.asString() == "integerResource" && fqn == COMPOSE_INTEGER_RESOURCE_FQN -> {
        if (callee.parameters.any { it.varargElementType != null }) null else ResourceKind.INT
      }
      callee.name.asString() == "colorResource" && fqn == COMPOSE_COLOR_RESOURCE_FQN -> {
        if (callee.parameters.any { it.varargElementType != null }) {
          null
        } else if (!colorWrapAvailable) {
          null
        } else {
          ResourceKind.COLOR
        }
      }
      callee.name.asString() == "dimensionResource" && fqn == COMPOSE_DIMENSION_RESOURCE_FQN -> {
        if (callee.parameters.any { it.varargElementType != null }) {
          null
        } else if (!dimenWrapAvailable) {
          null
        } else {
          ResourceKind.DIMEN
        }
      }
      else -> null
    }
  }

  /** Builds `Color(Interpreter.resourceColor(key, <orig>.toArgb().toLong()).toInt())`. */
  private fun buildColorWrap(key: String, original: IrCall): IrExpression? {
    val resourceColorSym = resourceColor ?: return null
    val toArgbSym = composeColorToArgb ?: return null
    val colorFactorySym = composeColorFactoryInt ?: return null

    // <orig>.toArgb(): `original` is the extension receiver.
    val toArgbCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, toArgbSym)
    for ((index, param) in toArgbSym.owner.parameters.withIndex()) {
      if (param.kind == IrParameterKind.ExtensionReceiver) {
        toArgbCall.arguments[index] = original
      }
    }

    // <toArgbCall>.toLong()
    val intToLong = pluginContext.irBuiltIns.intClass.owner.declarations
      .asSequence()
      .filterIsInstance<IrSimpleFunction>()
      // Only the dispatch receiver.
      .firstOrNull { it.name.asString() == "toLong" && it.parameters.size == 1 }
      ?.symbol ?: return null
    val argbLongCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, intToLong)
    for ((index, param) in intToLong.owner.parameters.withIndex()) {
      if (param.kind == IrParameterKind.DispatchReceiver) {
        argbLongCall.arguments[index] = toArgbCall
      }
    }

    // Interpreter.resourceColor(key, default = argbLong)
    val lookupCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, resourceColorSym)
    for ((index, param) in resourceColorSym.owner.parameters.withIndex()) {
      when {
        param.kind == IrParameterKind.DispatchReceiver ->
          lookupCall.arguments[index] = IrGetObjectValueImpl(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, interpreterObject!!.defaultType, interpreterObject!!,
          )
        param.name.asString() == "key" ->
          lookupCall.arguments[index] = IrConstImpl.string(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.stringType, key,
          )
        param.name.asString() == "default" ->
          lookupCall.arguments[index] = argbLongCall
      }
    }

    // <lookupCall>.toInt()
    val longToInt = pluginContext.irBuiltIns.longClass.owner.declarations
      .asSequence()
      .filterIsInstance<IrSimpleFunction>()
      .firstOrNull { it.name.asString() == "toInt" && it.parameters.size == 1 }
      ?.symbol ?: return null
    val toIntCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, longToInt)
    for ((index, param) in longToInt.owner.parameters.withIndex()) {
      if (param.kind == IrParameterKind.DispatchReceiver) {
        toIntCall.arguments[index] = lookupCall
      }
    }

    // Color(<toIntCall>): a top-level factory with no receiver.
    val colorCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, colorFactorySym)
    for ((index, param) in colorFactorySym.owner.parameters.withIndex()) {
      if (param.kind == IrParameterKind.Regular) {
        colorCall.arguments[index] = toIntCall
      }
    }
    return colorCall
  }

  /** Builds `Dp(Interpreter.resourceDp(key, <orig>.value))`. */
  private fun buildDimenWrap(key: String, original: IrCall): IrExpression? {
    val resourceDpSym = resourceDp ?: return null
    val dpValueGetterSym = composeDpValueGetter ?: return null
    val dpCtorSym = composeDpCtor ?: return null

    // <orig>.value: the `Dp` getter with `original` as dispatch receiver.
    val valueCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, dpValueGetterSym)
    for ((index, param) in dpValueGetterSym.owner.parameters.withIndex()) {
      if (param.kind == IrParameterKind.DispatchReceiver) {
        valueCall.arguments[index] = original
      }
    }

    // Interpreter.resourceDp(key, default = <valueCall>)
    val lookupCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, resourceDpSym)
    for ((index, param) in resourceDpSym.owner.parameters.withIndex()) {
      when {
        param.kind == IrParameterKind.DispatchReceiver ->
          lookupCall.arguments[index] = IrGetObjectValueImpl(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, interpreterObject!!.defaultType, interpreterObject!!,
          )
        param.name.asString() == "key" ->
          lookupCall.arguments[index] = IrConstImpl.string(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.stringType, key,
          )
        param.name.asString() == "default" ->
          lookupCall.arguments[index] = valueCall
      }
    }

    // Dp(<lookupCall>): the value class's primary constructor.
    val dpCtor = IrConstructorCallImpl.fromSymbolOwner(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = composeDpClass!!.defaultType,
      constructorSymbol = dpCtorSym,
    )
    val regularIndex = dpCtorSym.owner.parameters.indexOfFirst { it.kind == IrParameterKind.Regular }
    if (regularIndex < 0) return null
    dpCtor.arguments[regularIndex] = lookupCall
    return dpCtor
  }

  /** The wrappable resource APIs. */
  private enum class ResourceKind { STRING, INT, COLOR, DIMEN }

  /** `Interpreter.resourceXxx(key, default = <originalCall>)`. */
  private fun buildLookupCall(
    getter: IrSimpleFunctionSymbol,
    key: String,
    original: IrCall,
  ): IrExpression {
    val call = IrCallImpl.fromSymbolOwner(original.startOffset, original.endOffset, getter)
    val owner = getter.owner
    for ((index, param) in owner.parameters.withIndex()) {
      when {
        param.kind == IrParameterKind.DispatchReceiver ->
          call.arguments[index] = IrGetObjectValueImpl(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, interpreterObject!!.defaultType, interpreterObject!!,
          )
        param.name.asString() == "key" ->
          call.arguments[index] = IrConstImpl.string(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.stringType, key,
          )
        param.name.asString() == "default" ->
          call.arguments[index] = original
      }
    }
    return call
  }

  // ── Predicates (same logic as LiteralWrapTransformer) ──

  private fun isComposableContext(fn: IrSimpleFunction): Boolean {
    if (fn.parameters.any { it.kind != IrParameterKind.DispatchReceiver && it.type.classFqName == COMPOSER_FQN }) {
      return true
    }
    return fn.annotationsCompat.any { it.type.classFqName == COMPOSABLE_FQN }
  }

  private fun isRememberLikeCall(callee: IrSimpleFunction): Boolean {
    if (callee.name.asString() !in REMEMBER_LIKE_NAMES) return false
    var p = callee.parent
    if (p is IrClass) p = p.parent
    val pkg = (p as? org.jetbrains.kotlin.ir.declarations.IrPackageFragment)?.packageFqName?.asString() ?: return false
    return pkg == "androidx.compose.runtime" ||
      pkg == "androidx.compose.runtime.internal" ||
      pkg == "androidx.compose.runtime.saveable"
  }

  internal companion object {
    private val INTERPRETER_RUNTIME_PKG: FqName =
      FqName("com.skydoves.compose.hotswan.interpreter.runtime")
    private val INTERPRETER_OBJECT_CLASS_ID: ClassId =
      ClassId(INTERPRETER_RUNTIME_PKG, Name.identifier("Interpreter"))

    private val COMPOSER_FQN: FqName = FqName("androidx.compose.runtime.Composer")
    private val COMPOSABLE_FQN: FqName = FqName("androidx.compose.runtime.Composable")

    private const val COMPOSE_STRING_RESOURCE_FQN: String =
      "androidx.compose.ui.res.stringResource"
    private const val COMPOSE_INTEGER_RESOURCE_FQN: String =
      "androidx.compose.ui.res.integerResource"
    private const val COMPOSE_COLOR_RESOURCE_FQN: String =
      "androidx.compose.ui.res.colorResource"
    private const val COMPOSE_DIMENSION_RESOURCE_FQN: String =
      "androidx.compose.ui.res.dimensionResource"

    /** Package containing `Color`, the `Color(Int)` factory and `Color.toArgb()`. */
    private val COMPOSE_GRAPHICS_PKG: FqName = FqName("androidx.compose.ui.graphics")

    /** Package containing the `Dp` value class. */
    private val COMPOSE_UNIT_PKG: FqName = FqName("androidx.compose.ui.unit")

    /** FQN of `Color`, used to tell `Color.toArgb()` from any other `toArgb`. */
    private const val COMPOSE_COLOR_FQN: String = "androidx.compose.ui.graphics.Color"

    private val REMEMBER_LIKE_NAMES: Set<String> = setOf(
      "remember",
      "cache",
      "rememberSaveable",
      "rememberCoroutineScope",
      "rememberUpdatedState",
      "rememberInfiniteTransition",
      "produceState",
      "derivedStateOf",
      "mutableStateOf",
      "mutableStateListOf",
      "mutableStateMapOf",
      "key",
      "movableContentOf",
    )
  }
}
