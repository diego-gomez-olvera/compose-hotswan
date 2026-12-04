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

import org.jetbrains.kotlin.ir.declarations.IrAnnotationContainer
import org.jetbrains.kotlin.ir.declarations.IrMutableAnnotationContainer
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall

/**
 * Version-resilient access to `IrAnnotationContainer.annotations`, so one artifact compiled against
 * `kotlin-compiler-embeddable:2.4.x` reads and writes annotations correctly on both a 2.3.x and a 2.4.x
 * consumer compiler.
 *
 * Kotlin 2.4 narrowed the declared element type:
 *
 * ```
 * 2.3.21   interface IrAnnotationContainer { val annotations: List<IrConstructorCall> }
 * 2.4.10   interface IrAnnotationContainer { val annotations: List<IrAnnotation>      }
 * ```
 *
 * `IrAnnotation : IrConstructorCall` in both versions and the erased JVM descriptors are identical, so
 * nothing fails to link. What fails is the `checkcast IrAnnotation` that kotlinc emits on every element
 * when iterating `declaration.annotations` in a module compiled against 2.4. On a 2.3.x compiler that
 * cast throws a `ClassCastException`, which no linkage check catches and which surfaces only as a failed
 * consumer compile.
 *
 * [annotationsCompat] re-types the list to the element type both compilers agree on. `List` is
 * covariant, so the widening is free and the emitted cast becomes `checkcast IrConstructorCall`, which
 * holds everywhere. [addAnnotationCompat] handles the setter, which has no widening escape, by going
 * through the erased accessors reflectively.
 *
 * Mirror of `interpreter-compiler-pre/.../IrAnnotationCompat.kt`, kept module-local because neither
 * compiler module depends on the other.
 */
internal val IrAnnotationContainer.annotationsCompat: List<IrConstructorCall>
  get() = annotations

/**
 * Appends [annotation] through the erased `getAnnotations`/`setAnnotations` accessors.
 *
 * The typed setter takes `List<out IrConstructorCall>` on 2.3 and `List<out IrAnnotation>` on 2.4, and no
 * single source expression satisfies both. The element itself is whatever the caller supplies; the only
 * caller passes a deep copy of an annotation already on the tree, so it has the type the loaded compiler
 * expects.
 */
internal fun IrMutableAnnotationContainer.addAnnotationCompat(annotation: IrConstructorCall) {
  val cls = javaClass
  val getter = cls.methods.firstOrNull { it.name == "getAnnotations" && it.parameterCount == 0 }
  val setter = cls.methods.firstOrNull { it.name == "setAnnotations" && it.parameterCount == 1 }
  if (getter == null || setter == null) {
    error("IrMutableAnnotationContainer annotations accessors not found on ${cls.name}")
  }
  getter.isAccessible = true
  setter.isAccessible = true
  val current = getter.invoke(this) as? List<*> ?: emptyList<Any?>()
  setter.invoke(this, current + annotation)
}

/**
 * Removes [annotation] (by identity) through the same erased accessors: filtering the typed list would
 * cast every element to the 2.4 element type.
 */
internal fun IrMutableAnnotationContainer.removeAnnotationCompat(annotation: IrConstructorCall) {
  val cls = javaClass
  val getter = cls.methods.firstOrNull { it.name == "getAnnotations" && it.parameterCount == 0 }
  val setter = cls.methods.firstOrNull { it.name == "setAnnotations" && it.parameterCount == 1 }
  if (getter == null || setter == null) {
    error("IrMutableAnnotationContainer annotations accessors not found on ${cls.name}")
  }
  getter.isAccessible = true
  setter.isAccessible = true
  val current = getter.invoke(this) as? List<*> ?: return
  setter.invoke(this, current.filterNot { it === annotation })
}
