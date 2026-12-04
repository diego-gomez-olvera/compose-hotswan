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

import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.impl.IrGetObjectValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrSetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.visitors.IrTransformer

/**
 * Fixes the references to declarations outside a body that survive `deepCopyWithSymbols(...)`
 * when the body is moved into an `_INTERP` sibling. `DeepCopySymbolRemapper` only remaps
 * declarations found inside the copied subtree (locals, lambda parameters, nested classes); these
 * need a post-copy pass:
 *
 *  1. `IrReturn.returnTargetSymbol` still targets the source function, which fails IR validation
 *     ("IrReturn target not enclosing function"). Field initializers have no `return`: pass
 *     `srcFn = null` and `dstFn = null`.
 *  2. `IrGetValue` / `IrSetValue` of the source class's `thisReceiver`, which is not in scope in
 *     the sibling.
 *  3. `IrGetValue` / `IrSetValue` of the source function's value parameters. Field initializers
 *     have none: pass `paramMap = emptyMap()`.
 *
 * Apply with `body.transform(retargeter, null) as IrBody` after the deep copy (or
 * `expr.transform(retargeter, null) as IrExpression` for a field initializer).
 *
 * When [superCallRewriter] is non-null, every `super.foo(...)` call is replaced by its result
 * after its children are retargeted, so the rewriter sees the sibling's `this` in `arguments[0]`.
 * The sibling extends `Any`, so a raw `invokespecial` to the user's superclass would not verify;
 * the rewriter routes it through the `Interpreter.dispatch` facade instead. Pass `null` for field
 * initializers.
 *
 * When [srcClassType] is non-null, a call whose dispatch receiver is the sibling's `this` and whose
 * callee expects `Foo` gets that receiver wrapped in an `IMPLICIT_CAST` to `Foo`. Without it, K2's
 * `SyntheticAccessorLowering` rejects calls to `private` members of `Foo` (for example the
 * synthetic setter of `private var x by mutableLongStateOf(0L)`) with "Dispatch receiver type
 * Foo_INTERP is not a subtype of Foo". At runtime, `Interpreter.dispatch` puts the real `Foo`
 * instance in local 0, so the emitted `CHECKCAST Foo` succeeds.
 */
internal class SiblingBodyRetargeter(
  private val srcFn: IrSimpleFunction?,
  private val dstFn: IrSimpleFunction?,
  private val srcThisReceiver: IrValueParameter?,
  private val dstThisReceiver: IrValueParameter?,
  private val paramMap: Map<IrValueParameter, IrValueParameter>,
  private val superCallRewriter: ((IrCall) -> IrExpression)? = null,
  /**
   * The source class's `defaultType` (`Foo`) on the member-method path; null for file facades and
   * field initializers.
   */
  private val srcClassType: IrType? = null,
  /**
   * The source receiver of an object's `@JvmStatic` member, whose copy is static: its reads become the
   * object itself, the rewrite kotlinc makes in the original ([JvmDescriptors.isJvmStaticInObject]).
   */
  private val objectReceiver: IrValueParameter? = null,
  /**
   * An inherited callee the sibling cannot reach on its own receiver (a `protected` member of a superclass in another
   * package): its call gets the same cast back to [srcClassType], so the backend's accessor lands in the user class,
   * which can reach it (#50).
   */
  private val reachedThroughUserClass: ((IrSimpleFunction) -> Boolean)? = null,
) : IrTransformer<Nothing?>() {

  @OptIn(UnsafeDuringIrConstructionAPI::class)
  override fun visitCall(expression: IrCall, data: Nothing?): IrExpression {
    val retargeted = super.visitCall(expression, data) as IrExpression
    if (superCallRewriter != null && retargeted is IrCall && retargeted.superQualifierSymbol != null) {
      return superCallRewriter.invoke(retargeted)
    }
    // Retype the dispatch receiver from `Foo_INTERP` back to `Foo` so `SyntheticAccessorLowering`
    // accepts calls to `private` members. Member-method path only.
    if (
      retargeted is IrCall &&
      srcClassType != null &&
      dstThisReceiver != null &&
      retargeted.superQualifierSymbol == null
    ) {
      val recv = retargeted.dispatchReceiver
      if (recv != null && recv.type == dstThisReceiver.type) {
        val calleeDispatchType = retargeted.symbol.owner.parameters
          .firstOrNull { it.kind == IrParameterKind.DispatchReceiver }?.type
        // Inherited `Any` members take `Any` as their receiver, which `Foo_INTERP` already is; a
        // cast would only emit a useless `CHECKCAST Object`.
        if (calleeDispatchType == srcClassType || reachedThroughUserClass?.invoke(retargeted.symbol.owner) == true) {
          retargeted.dispatchReceiver = IrTypeOperatorCallImpl(
            startOffset = recv.startOffset,
            endOffset = recv.endOffset,
            type = srcClassType,
            operator = IrTypeOperator.IMPLICIT_CAST,
            typeOperand = srcClassType,
            argument = recv,
          )
        }
      }
    }
    return retargeted
  }

  override fun visitReturn(expression: IrReturn, data: Nothing?): IrExpression {
    val t = super.visitReturn(expression, data) as IrReturn
    if (srcFn != null && dstFn != null && t.returnTargetSymbol == srcFn.symbol) {
      return IrReturnImpl(
        startOffset = t.startOffset,
        endOffset = t.endOffset,
        type = t.type,
        returnTargetSymbol = dstFn.symbol,
        value = t.value,
      )
    }
    return t
  }

  override fun visitGetValue(expression: IrGetValue, data: Nothing?): IrExpression {
    val sym = expression.symbol
    if (objectReceiver != null && sym == objectReceiver.symbol) {
      val objectClass = objectReceiver.type.classOrNull!!
      return IrGetObjectValueImpl(expression.startOffset, expression.endOffset, objectReceiver.type, objectClass)
    }
    if (srcThisReceiver != null && dstThisReceiver != null && sym == srcThisReceiver.symbol) {
      return IrGetValueImpl(
        startOffset = expression.startOffset,
        endOffset = expression.endOffset,
        type = dstThisReceiver.type,
        symbol = dstThisReceiver.symbol,
      )
    }
    for ((src, dst) in paramMap) {
      if (sym == src.symbol) {
        return IrGetValueImpl(
          startOffset = expression.startOffset,
          endOffset = expression.endOffset,
          type = dst.type,
          symbol = dst.symbol,
        )
      }
    }
    return super.visitGetValue(expression, data)
  }

  /**
   * A reassigned `var` value parameter survives deep copy as an [IrSetValue] that still targets the
   * source symbol; [visitGetValue] only fixes reads. The Compose IR phase makes `$composer` such a
   * `var` (`$composer = $composer.startRestartGroup(...)`), so without this a copied `@Composable`
   * body fails JVM codegen with "Non-mapped local declaration".
   */
  override fun visitSetValue(expression: IrSetValue, data: Nothing?): IrExpression {
    val t = super.visitSetValue(expression, data) as IrSetValue
    val sym = t.symbol
    val remapped: IrValueSymbol? = when {
      srcThisReceiver != null && dstThisReceiver != null && sym == srcThisReceiver.symbol ->
        dstThisReceiver.symbol
      else -> paramMap.entries.firstOrNull { it.key.symbol == sym }?.value?.symbol
    }
    if (remapped == null) return t
    return IrSetValueImpl(
      startOffset = t.startOffset,
      endOffset = t.endOffset,
      type = t.type,
      symbol = remapped,
      value = t.value,
      origin = t.origin,
    )
  }
}
