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

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irReturnUnit
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Injects the registry-consult prologue at the top of every eligible `@Composable` body:
 *
 * ```
 * if (HotSwanRegistry.consult(<funKey>, arrayOf(<source value params>))) return
 * <original compiled body>
 * ```
 *
 * When an override is installed for `<funKey>`, `HotSwanRegistry.consult` runs it (so the reloaded
 * body renders) and returns `true`, and the original body is skipped. With no override it returns
 * `false` and the original body runs. The emitted IR is deliberately minimal (one static call plus an
 * `if`/`return`, no synthetic class and no `Function1.invoke` resolution), because richer shapes are
 * fragile on the Kotlin/Native backend.
 *
 * **Ordering.** This pass runs after the Compose compiler's IR lowering (asserted by the sentinel in
 * [InterpreterIrGenerationExtension.generate]; on Kotlin/Native the Gradle plugin forces it with
 * `-Xcompiler-plugin-order=<compose> > <hotswan>`). The body therefore already starts with
 * `$composer.startRestartGroup(K)`, and prepending at `statements[0]` puts the guard before it, so the
 * early-return path never opens the restart group and start/end calls stay balanced.
 *
 * **funKey.** [composableFunKey]: the hash of the fq-name plus the receiver and parameter type
 * signature. `String.hashCode()` is identical on the compiler JVM and the Kotlin/Native runtime, so the
 * transport installing an override computes the same key.
 *
 * **No-op.** If `HotSwanRegistry.consult` is not on the module's classpath, nothing is injected.
 *
 * **Scope.** Only Unit-returning, user-defined, block-bodied `@Composable` functions. Value-returning
 * composables, composable lambdas and synthetic functions are left untouched.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class RegistryPrologueInjector(
  private val pluginContext: IrPluginContext,
) {

  /** `com.skydoves.compose.hotswan.reload.HotSwanRegistry`, or null when absent (no-op). */
  private val registryObject: IrClassSymbol? =
    pluginContext.referenceClass(HOTSWAN_REGISTRY_CLASS_ID)

  /** `HotSwanRegistry.consult(key: Int, args: Array<Any?>): Boolean`, or null when absent (no-op). */
  private val consultFn: IrSimpleFunctionSymbol? =
    pluginContext.referenceFunctions(CONSULT_CALLABLE_ID).firstOrNull()

  private val arrayOfFn: IrSimpleFunctionSymbol =
    pluginContext.referenceFunctions(ARRAY_OF_CALLABLE_ID).first()

  private val available: Boolean = registryObject != null && consultFn != null

  /**
   * Walks [moduleFragment] and injects the prologue into every eligible `@Composable`. Returns the number
   * of functions instrumented (0 when the registry is absent or nothing is eligible).
   *
   * @param exclude functions the adapter pass ([ReloadableAdapterInjector]) already claimed. The adapter
   *   shape replaces the early-return prologue for those, so they must not also get a `consult` guard.
   */
  fun inject(moduleFragment: IrModuleFragment, exclude: Set<IrSimpleFunction> = emptySet()): Int {
    if (!available) return 0
    var injected = 0
    val visitor = object : IrVisitorVoid() {
      override fun visitElement(element: org.jetbrains.kotlin.ir.IrElement) {
        element.acceptChildrenVoid(this)
      }

      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        if (declaration !in exclude && tryInject(declaration)) injected++
        declaration.acceptChildrenVoid(this)
      }
    }
    moduleFragment.acceptChildrenVoid(visitor)
    return injected
  }

  /** @return true iff [fn] was eligible and had the prologue prepended. */
  private fun tryInject(fn: IrSimpleFunction): Boolean {
    if (fn.origin != IrDeclarationOrigin.DEFINED) return false
    if (fn.returnType != pluginContext.irBuiltIns.unitType) return false
    if (!isComposableContext(fn)) return false
    val body = fn.body as? IrBlockBody ?: return false
    val fqName = fn.fqNameWhenAvailable?.asString() ?: return false
    // The key covers the value-parameter signature (so overloads with the same fqName differ) and the
    // receiver tokens (so `fun A.Foo(s)` differs from a top-level `fun Foo(s)`). Shared with the adapter
    // injector and byte-identical to the runtime computation.
    val key = composableFunKey(fqName, fn)

    val builder = DeclarationIrBuilder(pluginContext, fn.symbol)
    // HotSwanRegistry.consult(<key>, arrayOf(<source value params>)) : Boolean
    val consultCall = IrCallImpl.fromSymbolOwner(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      symbol = consultFn!!,
    ).apply {
      for ((index, param) in consultFn.owner.parameters.withIndex()) {
        when {
          param.kind == IrParameterKind.DispatchReceiver ->
            arguments[index] = builder.irGetObject(registryObject!!)
          param.name.asString() == PARAM_KEY ->
            arguments[index] = IrConstImpl.int(
              SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.intType, key,
            )
          param.name.asString() == PARAM_ARGS ->
            arguments[index] = buildArgsArray(fn, builder)
        }
      }
    }
    // Prepended at statements[0], so it lands before $composer.startRestartGroup(K).
    val guard = builder.irIfThen(
      type = pluginContext.irBuiltIns.unitType,
      condition = consultCall,
      thenPart = builder.irReturnUnit(),
    )
    body.statements.add(0, guard)

    System.out.println(
      "[HotSwan v2] injected funKey prologue into `$fqName` (funKey=$key)",
    )
    return true
  }

  /**
   * Compose context: a `$composer: Composer` value parameter (added by Compose's IR lowering to every
   * `@Composable`), or the raw `@Composable` annotation as a fallback. Mirrors
   * [LiteralWrapTransformer.isComposableContext].
   */
  private fun isComposableContext(fn: IrSimpleFunction): Boolean {
    if (fn.parameters.any { it.kind != IrParameterKind.DispatchReceiver && it.type.classFqName == COMPOSER_FQN }) {
      return true
    }
    return fn.annotationsCompat.any { it.type.classFqName == COMPOSABLE_FQN }
  }

  /**
   * `arrayOf<Any?>(<receivers...>, <source value params...>)`: the composable's context parameters and
   * extension receiver followed by its declared value parameters, excluding the Compose-synthetic
   * `$composer`/`$changed`/`$default` parameters (so `Greeting(sink)` passes `[sink]`). Uses the same
   * parameter list ([hotswanBlockParams]) that feeds the funKey, so the args always match the key.
   */
  private fun buildArgsArray(fn: IrSimpleFunction, builder: DeclarationIrBuilder): IrExpression {
    val sourceParams = fn.hotswanBlockParams()
    val anyNType = pluginContext.irBuiltIns.anyNType
    return IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, arrayOfFn).apply {
      typeArguments[0] = anyNType
      val varargIndex = symbol.owner.parameters.indexOfFirst { it.kind == IrParameterKind.Regular }
      arguments[varargIndex] = IrVarargImpl(
        startOffset = SYNTHETIC_OFFSET,
        endOffset = SYNTHETIC_OFFSET,
        type = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType),
        varargElementType = anyNType,
        elements = sourceParams.map { builder.irGet(it) },
      )
    }
  }

  internal companion object {
    private val RELOAD_PKG: FqName = FqName("com.skydoves.compose.hotswan.reload")

    private val HOTSWAN_REGISTRY_CLASS_ID: ClassId =
      ClassId(RELOAD_PKG, Name.identifier("HotSwanRegistry"))

    private val CONSULT_CALLABLE_ID: CallableId = CallableId(
      packageName = RELOAD_PKG,
      className = FqName("HotSwanRegistry"),
      callableName = Name.identifier("consult"),
    )

    private val ARRAY_OF_CALLABLE_ID: CallableId = CallableId(
      packageName = FqName("kotlin"),
      callableName = Name.identifier("arrayOf"),
    )

    private val COMPOSER_FQN: FqName = FqName("androidx.compose.runtime.Composer")
    private val COMPOSABLE_FQN: FqName = FqName("androidx.compose.runtime.Composable")

    private const val PARAM_KEY: String = "key"
    private const val PARAM_ARGS: String = "args"
  }
}
