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

import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.types.classFqName

/**
 * One spilled local in a `SuspendLambda`'s `invokeSuspend`.
 *
 * At this plugin's IR phase suspend lambdas are still `IrFunctionExpression`s; the
 * `SuspendLambda` subclass and its spill-field layout are produced later by kotlinc, and only the
 * `invokeSuspend` / `create` / `invoke` bodies are rewritten afterwards to dispatch through
 * `Interpreter.dispatch(...)`. kotlinc's output is the source of truth for the layout, so these
 * types are a verification utility: they check that the classes being rewritten carry the
 * `@SpilledVariable(localName, fieldName)` annotations and the spill layout the interpreter
 * expects.
 *
 * - [localName]: the source-level local name (`"scope"`, `"result"`). Informational only.
 * - [fieldName]: the JVM field name Kotlin chose for the spill (`"L$0"`, `"I$0"`). Must match the
 *   field on the class verbatim, because the state-machine bytecode running in the interpreter
 *   reads and writes it by name.
 * - [descriptor]: the field's JVM type descriptor (`"Ljava/lang/Object;"`, `"I"`, `"J"`, `"F"`,
 *   `"D"`), derived by the caller from the variable's IR type (see [JvmDescriptors]).
 */
internal data class Spill(
  val localName: String,
  val fieldName: String,
  val descriptor: String,
)

/**
 * The five spill categories Kotlin's coroutine lowering uses, identified by the prefix character of
 * the spill field name and the matching JVM descriptor. Entries are only used through [entries].
 */
internal enum class SpillCategory(
  val prefix: Char,
  val descriptor: String,
) {
  OBJECT('L', "Ljava/lang/Object;"),
  INT('I', "I"),
  LONG('J', "J"),
  FLOAT('F', "F"),
  DOUBLE('D', "D"),
  ;

  companion object {
    /**
     * @return the [SpillCategory] for a Kotlin-emitted spill field name (`"L$0"`, `"I$3"`), or
     *   `null` if [fieldName] does not match the `[LIJFD]\$\d+` shape.
     */
    fun fromFieldName(fieldName: String): SpillCategory? {
      if (fieldName.length < 3 || fieldName[1] != '$') return null
      return entries.firstOrNull { it.prefix == fieldName[0] }
    }

    /**
     * @return the [SpillCategory] for a JVM type descriptor, or `null` if [descriptor] is none of
     *   the five spill categories.
     */
    fun fromDescriptor(descriptor: String): SpillCategory? =
      entries.firstOrNull { it.descriptor == descriptor }
  }
}

/**
 * Pure parsing utilities for the `SpilledVariable` annotation. No IR mutation and no module walk:
 * callers pass `IrConstructorCall`s or `IrVariable`s and get typed [Spill] triples back. The parser
 * does not care whether the annotations were read from IR or from bytecode.
 *
 * `IrConst.value` is `Any?` whose runtime type matches the literal kind, so the annotation's
 * `(String, String)` arguments are read with `as? String`.
 */
internal object SpillParser {

  /** FQN of Kotlin's coroutine-lowering spill annotation, stable across Kotlin versions. */
  const val SPILLED_VARIABLE_FQN: String = "kotlin.coroutines.jvm.internal.SpilledVariable"

  /**
   * The `(localName, fieldName)` pair if [call] is a `@SpilledVariable(...)` constructor call;
   * otherwise `null` (wrong annotation, fewer than two arguments, or non-`String` constants).
   */
  fun parseAnnotation(call: IrConstructorCall): Pair<String, String>? {
    val fqn = call.type.classFqName?.asString() ?: return null
    if (fqn != SPILLED_VARIABLE_FQN) return null
    if (call.arguments.size < 2) return null
    val localName = (call.arguments[0] as? IrConst)?.value as? String ?: return null
    val fieldName = (call.arguments[1] as? IrConst)?.value as? String ?: return null
    return localName to fieldName
  }

  /**
   * Extracts every `SpilledVariable` pair from [annotations], pairs each with the caller-provided
   * JVM type [descriptor], and returns them sorted by [spillComparator] for deterministic output.
   */
  fun parseSpillsFromAnnotations(
    annotations: List<IrConstructorCall>,
    descriptor: String,
  ): List<Spill> =
    annotations
      .mapNotNull(::parseAnnotation)
      .map { (localName, fieldName) -> Spill(localName, fieldName, descriptor) }
      .sortedWith(spillComparator)

  /**
   * Parses the `SpilledVariable` annotations of each `(IrVariable, descriptor)` pair and returns
   * the combined sorted list.
   */
  fun parseSpills(variables: List<Pair<IrVariable, String>>): List<Spill> {
    val all = mutableListOf<Spill>()
    for ((variable, descriptor) in variables) {
      val spillAnnotations = variable.annotationsCompat.filter {
        it.type.classFqName?.asString() == SPILLED_VARIABLE_FQN
      }
      all += parseSpillsFromAnnotations(spillAnnotations, descriptor)
    }
    return all.sortedWith(spillComparator)
  }

  /**
   * Deterministic order matching kotlinc's own: by category prefix (`D` < `F` < `I` < `J` < `L`),
   * then by numeric suffix (`L$0` < `L$1`). Byte comparisons against kotlinc's output rely on this;
   * a kotlinc release that changes the convention will surface here.
   */
  private val spillComparator: Comparator<Spill> = compareBy(
    { it.fieldName.firstOrNull() ?: Char.MAX_VALUE },
    { it.fieldName.substringAfter('$', "").toIntOrNull() ?: Int.MAX_VALUE },
  )
}
