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

import org.jetbrains.kotlin.ir.declarations.IrAnnotationContainer
import org.jetbrains.kotlin.ir.expressions.IrAnnotation
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.impl.IrAnnotationImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET

/**
 * Builds IR annotations so one plugin artifact (compiled against Kotlin 2.4.21) also runs on 2.3.x compilers.
 *
 * Kotlin 2.4 retyped `IrAnnotationContainer.annotations` to `List<IrAnnotation>`, and a plain `IrConstructorCallImpl`
 * added there fails with a ClassCastException. A direct `IrAnnotationImpl.fromSymbolOwner` call works on both: the
 * accessors' erased descriptors are identical, the builder has the same descriptor in 2.3.21 and 2.4.21, and 2.3.21
 * already produces `IrAnnotationImpl` elements itself. Members whose descriptors do differ must stay reflective
 * (`registerExtensionCompat`); `Kotlin23xConsumerAbiTest` enforces this against a real 2.3.21 jar.
 */
internal object IrAnnotationCompat {

  /** A synthetic annotation, typed [IrAnnotation] as 2.4 requires (and an `IrConstructorCall` for 2.3). */
  fun buildAnnotation(
    type: IrType,
    constructorSymbol: IrConstructorSymbol,
    startOffset: Int = SYNTHETIC_OFFSET,
    endOffset: Int = SYNTHETIC_OFFSET,
  ): IrAnnotation = IrAnnotationImpl.fromSymbolOwner(
    startOffset,
    endOffset,
    type,
    constructorSymbol,
  )
}

/**
 * `annotations` as `List<IrConstructorCall>`: iterating the 2.4-typed list bakes in a `checkcast IrAnnotation` that a
 * 2.3.x compiler's elements need not pass.
 */
internal val IrAnnotationContainer.annotationsCompat: List<IrConstructorCall>
  get() = annotations
