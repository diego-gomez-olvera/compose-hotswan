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
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithName
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Wraps composable call sites in `key(stableKey) { call() }` before the Compose compiler runs, so Compose lowers each
 * into a movable group with a stable identity that survives body edits.
 *
 * Wrapped: calls in a `@Composable` function's body and in lambdas passed to `@Composable`-typed parameters. Not
 * wrapped: calls that carry a `@Composable` lambda themselves (see [visitCall]), the utilities in `SKIP_WRAPPING`, and
 * calls in lambdas passed to non-composable parameters (`onClick`, `remember`). This pass runs before
 * `ComposableLambdaAnnotator`, so a composable lambda is recognized by the parameter type it is passed to, not by its
 * own (still missing) annotation.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
@Suppress("DEPRECATION_ERROR", "DEPRECATION")
public class CallSiteKeyInjector(
  private val pluginContext: IrPluginContext,
) : IrElementTransformerVoid() {

  private companion object {
    // Not wrapped: key() itself; remember/effect/CompositionLocal APIs, which are not UI structure; and hotswanStateKey,
    // which reads the hash of its caller's group (a group of its own would shift later states' keys onto neighbours).
    private val SKIP_WRAPPING = setOf(
      "key", "remember", "rememberSaveable", "rememberCoroutineScope",
      "CompositionLocalProvider", "ProvidableCompositionLocal",
      "DisposableEffect", "LaunchedEffect", "SideEffect",
      "derivedStateOf", "produceState", "rememberUpdatedState",
      "currentRecomposeScope", "hotswanStateKey",
    )
  }

  // `key(vararg keys, block)`, resolved with `referenceFunctions(CallableId)`: the file-facade lookup returns null on K2.
  private val keyFunctionSymbol = run {
    val callableId = CallableId(
      packageName = FqName("androidx.compose.runtime"),
      callableName = Name.identifier("key"),
    )
    pluginContext.referenceFunctions(callableId).firstOrNull { sym ->
      sym.owner.parameters.count { it.kind == org.jetbrains.kotlin.ir.declarations.IrParameterKind.Regular } == 2
    }
  }

  private val composableAnnotationClass = pluginContext.referenceClass(
    ClassId(FqName("androidx.compose.runtime"), Name.identifier("Composable")),
  )

  private var currentFunction: IrSimpleFunction? = null
  private var perNameCounter = mutableMapOf<String, Int>()

  /** Lambdas passed to `@Composable`-typed parameters, mapped to their scope hash; filled before descending into them. */
  private val composableLambdaScopes = mutableMapOf<IrSimpleFunction, Int>()

  /**
   * The enclosing scope's identity mixed into [computeStableKey]: `name * 31 + parentName` for a named function, and for
   * an anonymous composable lambda the owning scope plus the call site it was passed to.
   */
  private var currentScopeHash: Int = 0

  /** Per scope, `"<callee>#<paramIndex>"` to how many such lambdas this scope has handed out. */
  private var perLambdaSiteCounter = mutableMapOf<String, Int>()

  override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
    val prevFunction = currentFunction
    val prevCounter = perNameCounter
    val prevScopeHash = currentScopeHash
    val prevLambdaSiteCounter = perLambdaSiteCounter

    currentFunction = declaration
    perNameCounter = mutableMapOf()
    perLambdaSiteCounter = mutableMapOf()
    currentScopeHash = composableLambdaScopes[declaration] ?: namedScopeHash(declaration)

    val result = super.visitSimpleFunction(declaration)

    currentFunction = prevFunction
    perNameCounter = prevCounter
    currentScopeHash = prevScopeHash
    perLambdaSiteCounter = prevLambdaSiteCounter

    return result
  }

  override fun visitCall(expression: IrCall): IrExpression {
    // Claim this call's composable lambda arguments before descending into them.
    val carriesComposableLambda = collectComposableLambdaArguments(expression)

    val call = super.visitCall(expression) as IrCall

    if (keyFunctionSymbol == null || composableAnnotationClass == null) return call
    if (!isComposableCall(call)) return call
    // Inline composables are wrapped too: the key lets Compose isolate parameter changes in the movable group.
    // Containers are skipped below.
    val calleeName = call.symbol.owner.name.asString()
    if (calleeName in SKIP_WRAPPING) return call

    // Key the leaves, never the containers: wrapping a call that carries a `@Composable` lambda re-parents that lambda,
    // changing its durable key and so the name of its `ComposableSingletons` field. ART cannot add that field to the
    // loaded class, so the next composition would fail with `NoSuchFieldError`. Containers' content carries the keys.
    if (carriesComposableLambda) return call

    val fn = currentFunction ?: return call
    if (!isComposableFunction(fn) && fn !in composableLambdaScopes) return call

    return wrapInKeyCall(call, fn)
  }

  /**
   * Registers each lambda passed to a `@Composable`-typed parameter with scope hash
   * `enclosingScope * 31 + (<callee>#<paramIndex>, ordinal)`: the call site's identity, not the lambda's file position.
   * Sibling lambdas never collide, and inserting a `Row { }` above a `Column { }` leaves the `Column`'s keys unchanged.
   */
  private fun collectComposableLambdaArguments(expression: IrCall): Boolean {
    if (composableAnnotationClass == null) return false
    var carriesComposableLambda = false
    val callee = expression.symbol.owner
    for ((index, param) in callee.parameters.withIndex()) {
      val arg = expression.arguments.getOrNull(index) ?: continue
      if (!isComposableFunctionType(param.type)) continue
      carriesComposableLambda = true
      val site = "${callee.name.asString()}#$index"
      val ordinal = perLambdaSiteCounter.getOrDefault(site, 0)
      perLambdaSiteCounter[site] = ordinal + 1
      val scopeHash = currentScopeHash * 31 + (site.hashCode() * 31 + ordinal)
      collectLambdaFunctions(arg, scopeHash)
    }
    return carriesComposableLambda
  }

  /** Unwrap `IrBlock`/`IrComposite` wrappers and claim the lambda inside, if any. */
  private fun collectLambdaFunctions(expr: Any?, scopeHash: Int) {
    when (expr) {
      is org.jetbrains.kotlin.ir.expressions.IrFunctionExpression ->
        (expr.function as? IrSimpleFunction)?.let { composableLambdaScopes[it] = scopeHash }

      is org.jetbrains.kotlin.ir.expressions.IrContainerExpression ->
        expr.statements.lastOrNull()?.let { collectLambdaFunctions(it, scopeHash) }
    }
  }

  /** `@Composable`-ness of a function type, where a composable lambda's annotation lives. */
  private fun isComposableFunctionType(type: org.jetbrains.kotlin.ir.types.IrType): Boolean {
    return hasComposableAnnotation(type.annotations)
  }

  private fun namedScopeHash(fn: IrSimpleFunction): Int =
    fn.name.asString().hashCode() * 31 + (
      fn.parent.let { p -> if (p is IrDeclarationWithName) p.name.asString().hashCode() else 0 }
      )

  /** Whether the callee is `@Composable`, compared by fqName too because deserialized stubs may use another symbol. */
  private fun isComposableCall(call: IrCall): Boolean {
    return hasComposableAnnotation(call.symbol.owner.annotations)
  }

  private fun isComposableFunction(fn: IrSimpleFunction): Boolean {
    return hasComposableAnnotation(fn.annotations)
  }

  private fun hasComposableAnnotation(annotations: List<org.jetbrains.kotlin.ir.expressions.IrConstructorCall>): Boolean {
    return annotations.any { annotation ->
      val classifier = (annotation.type as? IrSimpleType)?.classifier
      // Primary: symbol identity (fast, works for same-module)
      if (classifier == composableAnnotationClass) return@any true
      // Fallback: FqName comparison (handles external deserialized stubs)
      if (classifier is org.jetbrains.kotlin.ir.symbols.IrClassSymbol) {
        val name = classifier.owner.name.asString()
        if (name == "Composable") {
          val parent = classifier.owner.parent
          if (parent is org.jetbrains.kotlin.ir.declarations.IrPackageFragment) {
            return@any parent.packageFqName.asString() == "androidx.compose.runtime"
          }
        }
      }
      false
    }
  }

  private fun computeStableKey(call: IrCall): Int {
    val calleeName = call.symbol.owner.name.asString()
    val ordinal = perNameCounter.getOrDefault(calleeName, 0)
    perNameCounter[calleeName] = ordinal + 1

    // For a named enclosing function `currentScopeHash` is `name * 31 + parentName`.
    return currentScopeHash * 31 + calleeName.hashCode() * 31 + ordinal
  }

  private fun wrapInKeyCall(call: IrCall, enclosingFn: IrSimpleFunction): IrExpression {
    val keySymbol = keyFunctionSymbol ?: return call
    val stableKey = computeStableKey(call)

    // Create anonymous @Composable lambda: { originalCall() }
    val lambdaFn = pluginContext.irFactory.buildFun {
      startOffset = SYNTHETIC_OFFSET
      endOffset = SYNTHETIC_OFFSET
      name = Name.special("<anonymous>")
      returnType = call.type
      visibility = DescriptorVisibilities.LOCAL
    }
    lambdaFn.parent = enclosingFn

    // Add @Composable annotation
    val composableConstructor = composableAnnotationClass!!.owner.constructors.firstOrNull()
    if (composableConstructor != null) {
      // Direct, non-reflective: the `.annotations` accessors share an erased descriptor on 2.3 and 2.4 (IrAnnotationCompat).
      lambdaFn.annotations += IrAnnotationCompat.buildAnnotation(
        type = composableConstructor.returnType,
        constructorSymbol = composableConstructor.symbol,
      )
    }

    // Lambda body: return originalCall()
    val body = pluginContext.irFactory.createBlockBody(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET)
    body.statements.add(
      IrReturnImpl(
        SYNTHETIC_OFFSET,
        SYNTHETIC_OFFSET,
        pluginContext.irBuiltIns.nothingType,
        lambdaFn.symbol,
        call,
      ),
    )
    lambdaFn.body = body

    // Lambda type: Function0<T> (Compose compiler will add @Composable semantics)
    val function0Class = pluginContext.referenceClass(
      ClassId(FqName("kotlin"), Name.identifier("Function0")),
    )!!
    val lambdaType = function0Class.typeWith(call.type)

    val lambdaExpr = IrFunctionExpressionImpl(
      SYNTHETIC_OFFSET,
      SYNTHETIC_OFFSET,
      type = lambdaType,
      function = lambdaFn,
      origin = IrStatementOrigin.LAMBDA,
    )

    // Creates `key(stableKey) { originalCall() }`, anchored at the enclosing function's start offset.
    //
    // Compose lowers it to `startMovableGroup(sourceKey, stableKey)`, where `sourceKey` hashes this call's offset relative
    // to the enclosing function, and reuse matches both halves. With `call.startOffset`, any length change earlier in the
    // function (one character in a literal) would change `sourceKey` and drop every slot under the group, lazy-list state
    // included. Anchoring at the function's start makes the distance always 0; `SYNTHETIC_OFFSET` would make it depend on
    // the function's position in the file. The enclosing function is the innermost one, lambdas included, because that is
    // what `ComposableFunctionBodyTransformer.sourceKey()` measures against.
    val keyCallOffset = enclosingFn.startOffset.takeIf { it >= 0 } ?: SYNTHETIC_OFFSET
    // Typed as the wrapped call, not as `key`'s bare `T` (the overload without a type): Compose gives the movable group
    // this type, and the JVM backend's array get/set fails on a `T` receiver (#71).
    val keyCall = IrCallImpl.fromSymbolOwner(
      keyCallOffset,
      keyCallOffset,
      call.type,
      keySymbol,
    ).apply {
      // Type argument: T = call's return type
      typeArguments[0] = call.type

      // key() is top-level: no receivers, only value parameters.
      val keyOwner = keySymbol.owner
      val varargParamIndex = keyOwner.parameters.indexOfFirst { it.varargElementType != null }
      val blockParamIndex = keyOwner.parameters.indexOfFirst { it.name.asString() == "block" }

      // Arg: vararg keys
      val anyNullableType = pluginContext.irBuiltIns.anyNType
      if (varargParamIndex >= 0) {
        arguments[varargParamIndex] = IrVarargImpl(
          SYNTHETIC_OFFSET, SYNTHETIC_OFFSET,
          type = pluginContext.irBuiltIns.arrayClass.typeWith(anyNullableType),
          varargElementType = anyNullableType,
        ).apply {
          elements += IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.intType, stableKey)
        }
      }

      // Arg: block lambda
      if (blockParamIndex >= 0) {
        arguments[blockParamIndex] = lambdaExpr
      }
    }

    return keyCall
  }
}
