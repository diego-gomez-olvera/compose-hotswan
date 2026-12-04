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

import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable

/**
 * The registry and Compose-group key shared by every Kotlin/Native hot-reload injector
 * ([RegistryPrologueInjector], [ReloadableAdapterInjector], [ComposableThunkInjector]) and the
 * runtime:
 * ```
 * "<fqName>(<receiverToken...>,<paramTypeFqn0>,<paramTypeFqn1>,...)".hashCode()
 * ```
 * It must stay byte-identical to the runtime's `hotswanFunKey(fqName, vararg paramTypeFqNames)`;
 * `String.hashCode()` is the same on the JVM and Kotlin/Native. The parameter types distinguish
 * overloads, which `fqName` alone would cross-wire. [receivers] lead the signature
 * ([receiverKeyToken]); a plain member needs none, since its `fqName` carries the class.
 */
internal fun composableFunKey(
  fqName: String,
  receivers: List<IrValueParameter>,
  sourceParams: List<IrValueParameter>,
): Int = composableFunKeyString(fqName, receivers, sourceParams).hashCode()

/**
 * [composableFunKey] for [fn] under [fqName], which is not always `fn.fqNameWhenAvailable`: an
 * external thunk target hashes its source FQN through `exitTargetFqName`. Injectors call this form
 * rather than the three-list form so no call site can omit the receivers.
 */
internal fun composableFunKey(fqName: String, fn: IrSimpleFunction): Int =
  composableFunKeyString(fqName, fn).hashCode()

/** The un-hashed twin of [composableFunKey] `(fqName, fn)`. */
internal fun composableFunKeyString(fqName: String, fn: IrSimpleFunction): String =
  composableFunKeyString(fqName, fn.hotswanReceiverParams(), fn.hotswanSourceValueParams())

/**
 * The unhashed key string behind [composableFunKey]. Must stay byte-identical to
 * `OpStreamProducer.stableKey` in `:interpreter-compiler-pre`, which re-derives the formula. Used
 * as a string key so a hash collision cannot make a declined composable look adapted.
 */
internal fun composableFunKeyString(
  fqName: String,
  receivers: List<IrValueParameter>,
  sourceParams: List<IrValueParameter>,
): String {
  val signature =
    (receivers.map { receiverKeyToken(it) } + sourceParams.map { bareTpTokenOrFq(it) }).joinToString(",")
  return "$fqName($signature)"
}

/**
 * The token for an extension receiver (`^ext:`) or context parameter (`^ctx:`) in a funKey
 * signature, so `fun A.Foo(s: String)` and a top-level `fun Foo(s: String)` get different keys.
 *
 * The other id formulas hashed into the same space (registered function ids, curated value exits,
 * omitted-slot ids with `@`, factory ids with `#`, getter / setter / CompositionLocal ids without
 * parentheses) are built from type tokens (class FQNs and `?0` / `?c0`) and their own markers, none
 * of which contain `^`, so a signature containing a receiver token cannot equal any of them. The
 * kind is spelled out so an extension and a context receiver of the same type cannot collide.
 */
internal fun receiverKeyToken(p: IrValueParameter): String = when (p.kind) {
  IrParameterKind.ExtensionReceiver -> RECEIVER_TOKEN_EXTENSION + bareTpTokenOrFq(p)
  else -> RECEIVER_TOKEN_CONTEXT + bareTpTokenOrFq(p)
}

/** [receiverKeyToken]'s extension-receiver marker. Mirrored by the producer and the KN runtime. */
internal const val RECEIVER_TOKEN_EXTENSION: String = "^ext:"

/** [receiverKeyToken]'s context-parameter marker. Mirrored by the producer and the KN runtime. */
internal const val RECEIVER_TOKEN_CONTEXT: String = "^ctx:"

/**
 * The parameter-type token: the class FQN, or for a type parameter `?<idx>` (the function's) or
 * `?c<idx>` (the class's), so `<A, B> F(a: A, b: B)` and `<A> F(a: A, b: A)` get distinct keys on
 * Kotlin/Native. Mirrored by the producer's `loweredParamTypeName`.
 */
internal fun bareTpTokenOrFq(p: IrValueParameter): String {
  p.type.classFqName?.asString()?.let { return it }
  val tp = (p.type.classifierOrNull as? IrTypeParameterSymbol)?.owner ?: return "?"
  val fn = p.parent as? IrSimpleFunction
  fn?.typeParameters?.indexOfFirst { it.symbol == tp.symbol }?.takeIf { it >= 0 }?.let { return "?$it" }
  (fn?.parent as? IrClass)?.typeParameters?.indexOfFirst { it.symbol == tp.symbol }
    ?.takeIf { it >= 0 }?.let { return "?c$it" }
  return "?"
}

/**
 * The reloadable-subject key string for this `@Composable`, as [ReloadableAdapterInjector] hashes
 * it for its `blockFor` site, or null without an FQN. Written to `op-stream-adapter-subjects.json`,
 * and byte-identical to the producer's `reloadableDecls[].key`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrSimpleFunction.hotswanReloadableSubjectKey(): String? =
  fqNameWhenAvailable?.asString()?.let {
    composableFunKeyString(it, hotswanReceiverParams(), hotswanSourceValueParams())
  }

/**
 * The receiver parameters of this `@Composable` (context parameters and extension receiver, in IR
 * order), in the order they enter both the funKey ([composableFunKeyString]) and the block
 * parameters ([hotswanBlockParams]). The dispatch receiver is excluded: `fqName` already carries
 * the class.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrSimpleFunction.hotswanReceiverParams(): List<IrValueParameter> =
  parameters.filter {
    it.kind == IrParameterKind.Context || it.kind == IrParameterKind.ExtensionReceiver
  }

/**
 * The reload block's parameters: [hotswanReceiverParams] then [hotswanSourceValueParams]. The
 * baseline lambda, the prologue's `consult` arguments and the producer's `OP_LOAD_PARAM` indices
 * all use this order; a mismatch would invoke an installed body with the wrong arity or slots.
 */
internal fun IrSimpleFunction.hotswanBlockParams(): List<IrValueParameter> =
  hotswanReceiverParams() + hotswanSourceValueParams()

/**
 * The source value parameters of this `@Composable`: its declared parameters without the synthetic
 * ones Compose's IR lowering appends (`$composer: Composer`, `$changed: Int`, `$default: Int`).
 * Their types form the overload-disambiguating [composableFunKey] signature.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrSimpleFunction.hotswanSourceValueParams(): List<IrValueParameter> =
  parameters.filter {
    it.kind == IrParameterKind.Regular &&
      it.type.classFqName?.asString() != COMPOSER_FQN_STRING &&
      !it.name.asString().startsWith("\$")
  }

/** `androidx.compose.runtime.Composer`, the synthetic parameter Compose threads through. */
internal const val COMPOSER_FQN_STRING: String = "androidx.compose.runtime.Composer"

/**
 * A `@Composable` lambda type after Compose's lowering: a `kotlin.FunctionN` with a
 * [COMPOSER_FQN_STRING] type argument (`@Composable () -> Unit` becomes
 * `Function2<Composer, Int, Unit>`). Shared by the two emitters that compute a callee's `$changed`
 * word (`ComposableThunkInjector` and `ReloadableAdapterInjector`), which must classify slots
 * identically.
 */
internal fun IrType.isLoweredComposableLambda(): Boolean {
  if (classFqName?.asString()?.startsWith("kotlin.Function") != true) return false
  val simple = this as? IrSimpleType ?: return false
  return simple.arguments.any { (it as? IrTypeProjection)?.type?.classFqName?.asString() == COMPOSER_FQN_STRING }
}
