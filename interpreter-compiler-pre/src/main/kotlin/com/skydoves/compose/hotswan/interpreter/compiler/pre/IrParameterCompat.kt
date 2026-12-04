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

import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI

/**
 * Whether this parameter, or the same parameter of any function it overrides, declares a default value: the meaning of
 * `org.jetbrains.kotlin.ir.util.hasDefaultValue()` through Kotlin 2.4. Kotlin 2.5 changed that function's JVM signature
 * (it gained a predicate parameter), so a call compiled against either line fails to link on the other.
 * `ConsumerFloorLinkageTest` keeps the replaced symbol out. Same as the copy in `interpreter-compiler`; the two modules
 * share no artifact.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrValueParameter.hasDefaultValueCompat(): Boolean {
  val seen = HashSet<IrValueParameter>()
  val pending = ArrayDeque<IrValueParameter>().apply { add(this@hasDefaultValueCompat) }
  while (pending.isNotEmpty()) {
    val p = pending.removeLast()
    if (!seen.add(p)) continue
    if (p.defaultValue != null) return true
    val owner = p.parent as? IrSimpleFunction ?: continue
    for (overridden in owner.overriddenSymbols) {
      overridden.owner.parameters.getOrNull(p.indexInParameters)?.let(pending::add)
    }
  }
  return false
}
