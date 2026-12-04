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

import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.isMarkedNullable

/**
 * `^kotlin\.Function\d+$`: the compiler's own arity-probe predicate, copied verbatim from
 * `TypeIntrinsics.KOTLIN_FUNCTION_INTERFACE_REGEX`. See [emitsFunctionArityProbe].
 */
private val KOTLIN_FUNCTION_N_FQ_NAME: Regex = Regex("""^kotlin\.Function\d+$""")

/**
 * Whether a checked cast to [type] makes the JVM backend emit the function-arity probe.
 *
 * Keyed on the exact classifier FqName, so the probe is absent for `kotlin.Function` itself, for
 * `kotlin.coroutines.SuspendFunctionN`, and for a user subtype of a function type. Nullability is not
 * consulted: `(@Composable (A, B) -> Unit)?` erases to the same `kotlin.Function4` and gets the probe too.
 * The probe is a JVM-backend intrinsic, so on Kotlin/Native ([isJvm] false) there is nothing to avoid.
 * See `DispatchBodyBuilder.irDispatchResultAs` for why the probe is wrong for Compose lambdas.
 */
internal fun emitsFunctionArityProbe(type: IrType, isJvm: Boolean): Boolean =
  isJvm && type.classFqName?.asString()?.let(KOTLIN_FUNCTION_N_FQ_NAME::matches) == true

/**
 * A checked cast of [value] to [type] without the JVM's function-arity probe. Emits a plain `CAST` for
 * every type without the probe ([emitsFunctionArityProbe]); for a `kotlin.FunctionN` target, an
 * `IMPLICIT_CAST` over a checked cast to [anyType]. Both lower to the same `CHECKCAST` and
 * `Intrinsics.checkNotNull`, but only the second drops `TypeIntrinsics.beforeCheckcastToFunctionOfArity`,
 * which reports the lowest `FunctionN` a value implements. `ComposableLambdaImpl` implements `Function2`
 * through `Function21`, so it answers 2 to a `Function3` cast and the cast throws (for example, in a
 * body reading a `@Composable (Int) -> Unit` parameter). A nullable target gets no null check.
 */
internal fun castSkippingFunctionArityProbe(
  value: IrExpression,
  type: IrType,
  anyType: IrType,
  isJvm: Boolean,
  startOffset: Int,
  endOffset: Int,
): IrExpression {
  if (!emitsFunctionArityProbe(type, isJvm)) {
    return IrTypeOperatorCallImpl(startOffset, endOffset, type, IrTypeOperator.CAST, type, value)
  }
  val nullChecked = if (type.isMarkedNullable()) {
    value
  } else {
    IrTypeOperatorCallImpl(startOffset, endOffset, anyType, IrTypeOperator.CAST, anyType, value)
  }
  return IrTypeOperatorCallImpl(startOffset, endOffset, type, IrTypeOperator.IMPLICIT_CAST, type, nullChecked)
}
