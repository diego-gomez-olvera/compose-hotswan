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

import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin

/**
 * [IrDeclarationOrigin] constants that stay linkable across Kotlin releases.
 *
 * Kotlin 2.3.20 changed the declared return type of the companion getters (`getDEFINED()` and friends)
 * from `IrDeclarationOriginImpl` to `IrDeclarationOrigin`. The return type is part of the JVM method
 * descriptor, so a direct reference compiled against 2.3.0 throws [NoSuchMethodError] on 2.3.20 and
 * newer. Looking the getter up by name works on both sides; the result is resolved once, on first use.
 */
internal object IrOrigins {

  val DEFINED: IrDeclarationOrigin by lazy {
    val companion = IrDeclarationOrigin.Companion
    companion.javaClass.getDeclaredMethod("getDEFINED").invoke(companion) as IrDeclarationOrigin
  }

  fun isDefined(origin: IrDeclarationOrigin): Boolean = origin.toString() == "DEFINED"
}
