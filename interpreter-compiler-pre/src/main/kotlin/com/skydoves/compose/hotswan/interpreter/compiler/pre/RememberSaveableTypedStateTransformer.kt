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
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrVarargElement
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Makes a keyless user `rememberSaveable` whose state type changes a new state on Android.
 *
 * The holder survives a reload, so changing `mutableStateOf("abc")` to `mutableIntStateOf(7)` in place would hand the
 * new code the old-typed value (a ClassCastException), as would restoring a saved value under another type. Each call
 * gets its type fingerprint ([StateTypeFingerprint]) as an extra input (`hotswanStateInput(fp)`; changed inputs
 * re-initialize) and in its saved-state key (`hotswanStateKey(slot, fp)`), moving to the overload that has a `key`
 * parameter if needed. A call with an explicit `key` is left alone.
 *
 * The slot is the name of the local the call initializes, or its position among unnamed calls, so inserting a state
 * above another does not shift saved values. Without the Android runtime functions on the classpath (a desktop compile)
 * nothing changes; `debug.hotswan.typedSaveable=false` turns the keys off at run time.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class RememberSaveableTypedStateTransformer(private val pluginContext: IrPluginContext) : IrElementTransformerVoid() {

  private val stateKeySymbol: IrSimpleFunctionSymbol? = runtimeFunction("hotswanStateKey", regularParams = 2)
  private val stateInputSymbol: IrSimpleFunctionSymbol? = runtimeFunction("hotswanStateInput", regularParams = 1)

  private val saveables: List<IrSimpleFunctionSymbol> = pluginContext.referenceFunctions(
    CallableId(FqName(SAVEABLE_PACKAGE), Name.identifier("rememberSaveable")),
  ).toList()

  /** The overload with a `key` parameter of the family a call bound: `saver` for a value, `stateSaver` for a state. */
  private fun keyedTarget(callee: IrSimpleFunction): IrSimpleFunctionSymbol? {
    val family = if (callee.parameterNames().contains("stateSaver")) "stateSaver" else "saver"
    return saveables.firstOrNull { sym ->
      val names = sym.owner.parameterNames()
      family in names && "key" in names && "init" in names && sym.owner.parameters.any { it.varargElementType != null }
    }
  }

  /** The local each call initializes, by the call: the slot that survives a state inserted above it. */
  private val namedCalls = HashMap<IrCall, String>()

  /** How many unnamed calls this pass keyed in the function being walked. */
  private var unnamed = 0

  override fun visitFunction(declaration: IrFunction): IrStatement {
    val outer = unnamed
    unnamed = 0
    try {
      return super.visitFunction(declaration)
    } finally {
      unnamed = outer
    }
  }

  override fun visitVariable(declaration: IrVariable): IrStatement {
    var init = declaration.initializer
    while (init is IrTypeOperatorCall) init = init.argument
    if (init is IrCall) namedCalls[init] = declaration.name.asString()
    return super.visitVariable(declaration)
  }

  override fun visitCall(expression: IrCall): IrExpression {
    val call = super.visitCall(expression) as IrCall
    val keyFn = stateKeySymbol ?: return call
    val inputFn = stateInputSymbol ?: return call
    val callee = call.symbol.owner
    if (callee.name.asString() != "rememberSaveable" || callee.packageName() != SAVEABLE_PACKAGE) return call
    val sourceNames = callee.parameterNames()
    val sourceKey = sourceNames.indexOf("key")
    if (sourceKey >= 0 && call.arguments[sourceKey] != null) return call
    val target = keyedTarget(callee) ?: return call
    val targetParams = target.owner.parameters
    val inputsIndex = targetParams.indexOfFirst { it.varargElementType != null }
    val keyIndex = targetParams.indexOfFirst { it.name.asString() == "key" }
    if (inputsIndex < 0 || keyIndex < 0 || call.typeArguments.size != target.owner.typeParameters.size) return call
    // An argument the keyed overload has no parameter for would be dropped, so such a call stays as written.
    val targetNames = targetParams.mapTo(HashSet()) { it.name.asString() }
    if (callee.parameters.indices.any { call.arguments[it] != null && sourceNames[it] !in targetNames }) return call

    val fp = StateTypeFingerprint.of(call.type)
    val inputs = ArrayList<IrVarargElement>()
    val sourceInputs = callee.parameters.indexOfFirst { it.varargElementType != null }
    when (val given = if (sourceInputs >= 0) call.arguments[sourceInputs] else null) {
      null -> Unit
      is IrVararg -> inputs.addAll(given.elements)
      else -> return call
    }
    inputs += IrCallImpl.fromSymbolOwner(call.startOffset, call.endOffset, inputFn).apply {
      type = pluginContext.irBuiltIns.anyType
      arguments[inputFn.owner.regularIndices().single()] = intConst(fp)
    }
    val anyNullable = pluginContext.irBuiltIns.anyNType
    return IrCallImpl.fromSymbolOwner(call.startOffset, call.endOffset, target).apply {
      type = call.type
      call.typeArguments.forEachIndexed { i, t -> typeArguments[i] = t }
      // Every other argument by name (`saver` / `stateSaver`, `init`); a defaulted one stays defaulted.
      targetParams.forEachIndexed { i, p ->
        val from = sourceNames.indexOf(p.name.asString())
        if (from >= 0 && i != inputsIndex && i != keyIndex) arguments[i] = call.arguments[from]
      }
      arguments[inputsIndex] = IrVarargImpl(
        SYNTHETIC_OFFSET,
        SYNTHETIC_OFFSET,
        type = pluginContext.irBuiltIns.arrayClass.typeWith(anyNullable),
        varargElementType = anyNullable,
      ).apply { elements.addAll(inputs) }
      arguments[keyIndex] = IrCallImpl.fromSymbolOwner(call.startOffset, call.endOffset, keyFn).apply {
        type = keyFn.owner.returnType
        val (slotIndex, fpIndex) = keyFn.owner.regularIndices()
        arguments[slotIndex] = intConst((namedCalls.remove(call) ?: "#${unnamed++}").hashCode())
        arguments[fpIndex] = intConst(fp)
      }
    }
  }

  private fun intConst(value: Int) = IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.intType, value)

  /** [name] in the runtime's package with exactly [regularParams] `Int` parameters and no type parameters, or null. */
  private fun runtimeFunction(name: String, regularParams: Int): IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(CallableId(FqName(RUNTIME_PACKAGE), Name.identifier(name))).firstOrNull { sym ->
      val owner = sym.owner
      owner.typeParameters.isEmpty() && owner.regularIndices().size == regularParams &&
        owner.regularIndices().all { owner.parameters[it].type.isInt() }
    }

  private fun IrSimpleFunction.regularIndices(): List<Int> =
    parameters.withIndex().filter { it.value.kind == IrParameterKind.Regular }.map { it.index }

  private fun IrSimpleFunction.parameterNames(): List<String> = parameters.map { it.name.asString() }

  /** A library's top-level function can sit in its file facade class, so climb past one. */
  private fun IrSimpleFunction.packageName(): String? {
    val p = parent.let { if (it is IrClass) it.parent else it }
    return (p as? IrPackageFragment)?.packageFqName?.asString()
  }

  private companion object {
    const val SAVEABLE_PACKAGE = "androidx.compose.runtime.saveable"
    const val RUNTIME_PACKAGE = "com.skydoves.compose.hotswan.interpreter.runtime"
  }
}

/** Runs [RememberSaveableTypedStateTransformer] over a module, before Compose lowers `rememberSaveable`. */
public class RememberSaveableTypedStateExtension : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    moduleFragment.transform(RememberSaveableTypedStateTransformer(pluginContext), null)
  }
}
