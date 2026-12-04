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

import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.isNullable
import org.jetbrains.kotlin.ir.util.kotlinFqName

/**
 * A state's type as a fingerprint built from its classes and type arguments by fully qualified name, so a `String`
 * state and an `Int` state at one place differ while a value edit keeps the same fingerprint. Shared by the iOS
 * promote pass ([RememberSaveablePromoter]) and the Android/JVM typed-state pass ([RememberSaveableTypedStateTransformer]).
 */
internal object StateTypeFingerprint {

  private const val MAX_TYPE_DEPTH = 16

  fun of(type: IrType): Int = ("hotswan-state-type:" + render(type)).hashCode()

  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun render(type: IrType, depth: Int = 0): String {
    if (depth > MAX_TYPE_DEPTH) return "…"
    // No `toString()` on a compiler type: `IrType.toString()` does not exist on the oldest Kotlin this plugin links
    // against (`ConsumerFloorLinkageTest`).
    val simple = type as? IrSimpleType ?: return "?"
    val head = when (val classifier = simple.classifier) {
      is IrClassSymbol -> classifier.owner.kotlinFqName.asString()
      is IrTypeParameterSymbol -> "<" + classifier.owner.name.asString() + ">"
      else -> "?"
    }
    val args = simple.arguments.map { (it as? IrTypeProjection)?.type }
    val shown = if (args.isEmpty()) "" else args.joinToString(",", "<", ">") { it?.let { a -> render(a, depth + 1) } ?: "*" }
    return head + shown + if (type.isNullable()) "?" else ""
  }
}
