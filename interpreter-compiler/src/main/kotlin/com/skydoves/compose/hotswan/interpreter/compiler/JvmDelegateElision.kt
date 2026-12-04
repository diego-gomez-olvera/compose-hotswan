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

import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrPropertyReference
import java.lang.reflect.Method

/**
 * Answers whether the JVM backend emits a `<name>$delegate` field for a delegated property or
 * optimizes the field away.
 *
 * ```kotlin
 * class CommonTextInputState {
 *   private val _input = mutableStateOf("")
 *   val input by _input          // no `input$delegate` field is emitted
 * }
 * ```
 *
 * At IR-extension time the property still carries a `PROPERTY_DELEGATE` backing field with an
 * initializer, and nothing in the IR says it is doomed. Two later JVM lowerings delete it and
 * re-route the accessors to the delegate source: `SingletonOrConstantDelegationLowering`
 * (constant, object, `this`, a final property read) and `PropertyReferenceDelegationLowering`
 * (`by this::y`). Code generated from `property.backingField` would then name a missing field, and
 * the interpreter would throw `NoSuchFieldError` inside the first composition.
 *
 * The rule belongs to the compiler and differs between the Kotlin lines this artifact is loaded
 * into (2.4.10 dropped two of the 2.3.21 entry points), and each predicate is a private local
 * function. So this calls the compiler's own entry points by name rather than re-deriving them; a
 * line that lacks one cannot fail to link. A compiler that answers none of them is reported once
 * through [unavailableReason] and treated as "no elision".
 */
internal object JvmDelegateElision {

  /**
   * `JvmIrLowerUtilsKt` entry points that answer "this delegated property's field is optimized
   * away", each `(IrProperty) -> IrExpression?`:
   *
   *  - `getSingletonOrConstantForOptimizableDelegatedProperty` (2.3.21, 2.4.10): `by _input`,
   *    `by SomeObject`, `by this`.
   *  - `getRichPropertyReferenceForOptimizableDelegatedProperty` (2.3.21, 2.4.10): `by this::y`.
   *  - `getPropertyReferenceForOptimizableDelegatedProperty` (2.3.21 only): the older spelling of
   *    the same question, which that line's `PropertyReferenceDelegationLowering` consults.
   */
  private val ENTRY_POINT_NAMES = listOf(
    "getSingletonOrConstantForOptimizableDelegatedProperty",
    "getRichPropertyReferenceForOptimizableDelegatedProperty",
    "getPropertyReferenceForOptimizableDelegatedProperty",
  )

  private const val UTILS_FQN = "org.jetbrains.kotlin.backend.jvm.lower.JvmIrLowerUtilsKt"

  /** Non-null once the loaded compiler answered none of [ENTRY_POINT_NAMES]. Reported once. */
  @Volatile
  var unavailableReason: String? = null
    private set

  private val entryPoints: List<Method> by lazy {
    // Resolve against the compiler's classloader: the plugin jar is loaded into kotlinc, and only
    // `IrProperty`'s loader can see the backend's lowering utils.
    val loader = IrProperty::class.java.classLoader
    val utils = try {
      Class.forName(UTILS_FQN, false, loader)
    } catch (e: ClassNotFoundException) {
      unavailableReason = "$UTILS_FQN not found (${e.message})"
      return@lazy emptyList()
    }
    val found = ENTRY_POINT_NAMES.mapNotNull { name ->
      utils.methods.firstOrNull { m ->
        m.name == name && m.parameterCount == 1 && m.parameterTypes[0] == IrProperty::class.java
      }
    }
    if (found.isEmpty()) {
      unavailableReason = "$UTILS_FQN answers none of $ENTRY_POINT_NAMES"
    }
    found.onEach { it.isAccessible = true }
  }

  /**
   * `true` when the JVM backend will not emit a backing field for [property], so neither a write
   * nor a read of `property.backingField` may be generated for it.
   */
  fun elidesBackingField(property: IrProperty): Boolean {
    if (!property.isDelegated || property.isFakeOverride) return false
    for (entry in entryPoints) {
      val answer = try {
        entry.invoke(null, property)
      } catch (t: Throwable) {
        // A throwing predicate says nothing about the field and must not fail the build.
        if (unavailableReason == null) {
          unavailableReason = "${entry.name} threw ${t.cause ?: t}"
        }
        null
      }
      if (answer != null) return true
    }
    return elidesUpgradedPropertyReference(property)
  }

  /**
   * `val r by this::y` on a compiler whose own entry point cannot answer yet.
   *
   * On 2.4, `getRichPropertyReferenceForOptimizableDelegatedProperty` expects an
   * `IrRichPropertyReference`, but a callable reference only becomes one in
   * `UpgradeCallableReferences`, which runs after every IR plugin. At this phase the node is still
   * an `IrPropertyReference`, so the entry point answers `null` for a field the backend will strip.
   *
   * Only the node test is restated here. Whether the accessors are ones the lowering can re-point
   * is still answered by the compiler's `getReturnsResultOfStdlibCall` (a user-defined `getValue`
   * keeps the field). On 2.3.21 the older entry point already answers this shape.
   */
  private fun elidesUpgradedPropertyReference(property: IrProperty): Boolean {
    if (property.backingField?.initializer?.expression !is IrPropertyReference) return false
    val stdlibAccessor = stdlibAccessorProbe ?: return false
    fun IrSimpleFunction?.isStdlibCall(): Boolean =
      this != null && stdlibAccessor.invoke(null, this) == true
    if (!property.getter.isStdlibCall()) return false
    return property.setter == null || property.setter.isStdlibCall()
  }

  /**
   * `JvmIrLowerUtilsKt.getReturnsResultOfStdlibCall(IrSimpleFunction)`, present on 2.3.21 and
   * 2.4.10. When absent, [elidesUpgradedPropertyReference] declines rather than guess.
   */
  private val stdlibAccessorProbe: Method? by lazy {
    val loader = IrProperty::class.java.classLoader
    val utils = try {
      Class.forName(UTILS_FQN, false, loader)
    } catch (e: ClassNotFoundException) {
      unavailableReason = unavailableReason ?: "$UTILS_FQN not found (${e.message})"
      return@lazy null
    }
    utils.methods.firstOrNull {
      it.name == "getReturnsResultOfStdlibCall" &&
        it.parameterCount == 1 &&
        it.parameterTypes[0] == IrSimpleFunction::class.java
    }?.also { it.isAccessible = true }
      ?: null.also {
        unavailableReason = unavailableReason ?: "$UTILS_FQN has no getReturnsResultOfStdlibCall"
      }
  }
}
