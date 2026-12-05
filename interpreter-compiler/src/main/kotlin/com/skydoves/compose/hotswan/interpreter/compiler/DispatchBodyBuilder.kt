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
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.InlineClassRepresentation
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irAs
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irIfNull
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irImplicitCast
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irReturnUnit
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrClassReferenceImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.types.starProjectedType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.erasedUpperBound
import org.jetbrains.kotlin.ir.util.isInterface
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.isTypeParameter
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.platform.jvm.isJvm

/**
 * Builds the dispatch body for an [IrSimpleFunction] without mutating it; [ClassSplitter] decides
 * which methods get it:
 * ```
 * return Interpreter.dispatch(<internalName>, <nameAndDesc>, arrayOf(<all params...>))
 *     as <returnType>
 * ```
 *
 * The cast handles unboxing, nullability and `Unit`; `kotlin.FunctionN` returns need special
 * handling ([irDispatchResultAs]). `args` holds every parameter in declaration order, including the
 * dispatch receiver and Compose's synthetic `$composer` / `$changed`; the interpreter unpacks them
 * by `nameAndDesc`. Runtime symbols are resolved lazily and fail fast with a remedy when
 * `interpreter-runtime` is missing.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class DispatchBodyBuilder(
  private val pluginContext: IrPluginContext,
) {

  private val interpreterObject: IrClassSymbol by lazy {
    pluginContext.referenceClass(INTERPRETER_OBJECT_CLASS_ID)
      ?: error(
        "$INTERPRETER_OBJECT_CLASS_ID not found on the consumer's classpath. " +
          "Add `implementation(\"com.github.skydoves.compose.hotswan:interpreter-runtime:<version>\")` " +
          "to the module's dependencies.",
      )
  }

  private val dispatchFn: IrSimpleFunctionSymbol by lazy {
    pluginContext.referenceFunctions(DISPATCH_CALLABLE_ID).firstOrNull()
      ?: error(
        "$DISPATCH_CALLABLE_ID not found — interpreter-runtime version may be too old " +
          "(it must provide the Interpreter.dispatch facade). Align interpreter-runtime with the plugin version.",
      )
  }

  /** `Interpreter.dispatchReady`, or `null` on a runtime that predates it (the body then stays stub-only). */
  private val dispatchReadyFn: IrSimpleFunctionSymbol? by lazy {
    pluginContext.referenceFunctions(DISPATCH_READY_CALLABLE_ID).firstOrNull()
  }

  /** Whether [buildGuardedBody] can guard anything: the runtime on the classpath has `dispatchReady`. */
  val canGuard: Boolean get() = dispatchReadyFn != null

  /**
   * [fn]'s body as [stub] behind `if (Interpreter.dispatchReady(<internalName>))`, then a call to [twin], which
   * holds [fn]'s compiled body (`ClassSplitter.keepCompiledBodiesBehindStubs`):
   * ```
   * if (Interpreter.dispatchReady("com/example/Foo")) { return <stub> }
   * return bar$hotswanCompiled(<every parameter>)
   * ```
   * On a device the dispatcher holds every class of the installed baseline, so those calls dispatch as before. Where
   * no dispatcher can exist (Android Studio's Compose Preview, #30), or the one there holds no baseline
   * of the class (#64), the method runs as compiled instead of throwing or returning a type default.
   *
   * `null` when the runtime has no `dispatchReady` (an older `interpreter-runtime`) or [stub] is not a block
   * body; the caller then keeps the stub alone.
   */
  fun buildGuardedBody(fn: IrSimpleFunction, internalName: String, stub: IrBody, twin: IrSimpleFunction): IrBody? {
    val ready = dispatchReadyFn ?: return null
    if (stub !is IrBlockBody) return null
    val unit = pluginContext.irBuiltIns.unitType
    return DeclarationIrBuilder(pluginContext, fn.symbol).irBlockBody {
      val condition = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, ready).apply {
        arguments[0] = irGetObject(interpreterObject)
        arguments[1] = IrConstImpl.string(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.stringType, internalName)
      }
      val dispatched = irBlock(resultType = unit) {
        for (statement in stub.statements) +statement
        // A `Unit` stub is the bare call; return so the twin is not called after it.
        if (fn.returnType == unit) +irReturnUnit()
      }
      +irIfThen(unit, condition, dispatched)
      val call = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, twin.symbol).apply {
        for ((i, p) in fn.parameters.withIndex()) arguments[i] = irGet(p)
      }
      +irReturn(call)
    }
  }

  /** `Interpreter.boxValueClass`, or `null` on a runtime that predates it. */
  private val boxValueClassFn: IrSimpleFunctionSymbol? by lazy {
    pluginContext.referenceFunctions(BOX_VALUE_CLASS_CALLABLE_ID).firstOrNull()
  }

  /**
   * Whether a dispatch return of [type] can be bridged: anything but a value class whose constructor this module cannot
   * call, which needs `Interpreter.boxValueClass` from the runtime on the classpath. `ClassSplitter` keeps a function
   * native when this is false, so a runtime older than the plugin costs that function its reload, not the build.
   */
  fun canBridgeReturn(type: IrType): Boolean {
    val valueClass = nonNullableValueClassOrNull(type) ?: unboxedNullableValueClassOrNull(type) ?: return true
    return constructorBridgeUsable(valueClass) || boxValueClassFn != null
  }

  /**
   * Whether [valueClass] and every value class it wraps have a primary constructor this module may call: present
   * in the IR (a class from another module keeps only its non-private constructors there) and not private.
   */
  private fun constructorBridgeUsable(valueClass: IrClass): Boolean {
    val ctor = valueClass.primaryConstructor ?: return false
    if (ctor.visibility == DescriptorVisibilities.PRIVATE) return false
    val underlying = ctor.parameters.firstOrNull { it.kind == IrParameterKind.Regular }?.type ?: return false
    return nonNullableValueClassOrNull(underlying)?.let(::constructorBridgeUsable) ?: true
  }

  private val arrayOfFn: IrSimpleFunctionSymbol by lazy {
    pluginContext.referenceFunctions(ARRAY_OF_CALLABLE_ID).first()
  }

  /**
   * Builds the new body for [fn] that dispatches to `Interpreter.dispatch(...)`.
   *
   * @param fn target function. Not mutated: the caller assigns `fn.body = buildDispatchBody(...)`.
   * @param internalName JVM internal name of the owning class (`"com/example/Foo"`): `fn.parent`'s
   *   for a member, the file facade class for a top-level function.
   * @param nameAndDesc method name plus JVM descriptor (`"bar(I)V"`), as computed by
   *   [JvmDescriptors.jvmNameAndDescOf].
   * @return a block body holding either the call (for `Unit`) or `return call as ReturnType`.
   */
  fun buildDispatchBody(
    fn: IrSimpleFunction,
    internalName: String,
    nameAndDesc: String,
  ): IrBody = DeclarationIrBuilder(pluginContext, fn.symbol).irBlockBody {
    val call = IrCallImpl.fromSymbolOwner(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      symbol = dispatchFn,
    ).apply {
      // arguments[0]: the `Interpreter` object (dispatch receiver).
      arguments[0] = irGetObject(interpreterObject)
      // arguments[1]: internalName
      arguments[1] = IrConstImpl.string(
        startOffset = SYNTHETIC_OFFSET,
        endOffset = SYNTHETIC_OFFSET,
        type = pluginContext.irBuiltIns.stringType,
        value = internalName,
      )
      // arguments[2]: nameAndDesc
      arguments[2] = IrConstImpl.string(
        startOffset = SYNTHETIC_OFFSET,
        endOffset = SYNTHETIC_OFFSET,
        type = pluginContext.irBuiltIns.stringType,
        value = nameAndDesc,
      )
      // arguments[3]: args, packed with arrayOf(...)
      arguments[3] = buildArgsArray(fn)
    }

    if (fn.returnType == pluginContext.irBuiltIns.unitType) {
      // Emit the call as a statement; irBlockBody returns Unit.
      +call
    } else {
      // A non-nullable value-class return is unboxed in the JVM signature while the interpreted
      // sibling returns it boxed, so a plain cast would fail; build
      // `MyValueClass(call as <underlying>)` instead. A nullable one the JVM also passes unboxed
      // gets the same bridge behind a null check; the rest stay boxed and use the plain cast.
      val valueClass = nonNullableValueClassOrNull(fn.returnType)
      val unboxedNullable = unboxedNullableValueClassOrNull(fn.returnType)
      if (valueClass != null) {
        +irReturn(buildValueClassBox(valueClass, fn.returnType, call, fn))
      } else if (unboxedNullable != null) {
        val result = irTemporary(call)
        // Non-null past the check, so the leaf cast is a bare CHECKCAST with no dead
        // `Intrinsics.checkNotNull`.
        val nonNull = irImplicitCast(irGet(result), pluginContext.irBuiltIns.anyType)
        +irReturn(
          irIfNull(
            fn.returnType,
            irGet(result),
            irNull(),
            buildValueClassBox(unboxedNullable, fn.returnType.makeNotNull(), nonNull, fn),
          ),
        )
      } else {
        // Cast `Any?` to the declared return type (primitive unboxing, nullable to non-null).
        +irReturn(irDispatchResultAs(call, fn.returnType))
      }
    }
  }

  /**
   * Coerces the `Any?` from `Interpreter.dispatch` to [type] for a `return`: a checked [irAs],
   * except for `kotlin.FunctionN` targets, which get an `IMPLICIT_CAST`.
   *
   * Both lower to `CHECKCAST`, but `CAST` also emits
   * `TypeIntrinsics.beforeCheckcastToFunctionOfArity`,
   * which reports the lowest `FunctionN` a value implements. `ComposableLambdaImpl` implements
   * `Function2` through `Function21`, so returning a `@Composable (A, B) -> Unit` (a `Function4`)
   * would throw a `ClassCastException` although the `CHECKCAST` itself passes. Skipping the probe
   * loses nothing: the `CHECKCAST` is the complete type check. [emitsFunctionArityProbe] is the
   * compiler's own predicate, so every other type keeps the checked cast.
   *
   * `IMPLICIT_CAST` also drops `Intrinsics.checkNotNull`, so a non-null target first goes through a
   * checked cast to `Any`, leaving the original guards minus the probe. Pinned by
   * `RealComposeDispatchReturnCastTest`.
   */
  private fun IrBuilderWithScope.irDispatchResultAs(value: IrExpression, type: IrType): IrExpression {
    if (!emitsFunctionArityProbe(type, pluginContext.platform.isJvm())) return irAs(value, type)
    // Restore the `checkNotNull` that `IMPLICIT_CAST` drops with a checked cast to `Any`, which
    // emits only the null check (everything is already an Object on the JVM). A nullable target
    // never had the check.
    val nullChecked = if (type.isMarkedNullable()) value else irAs(value, pluginContext.irBuiltIns.anyType)
    return IrTypeOperatorCallImpl(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = type,
      operator = IrTypeOperator.IMPLICIT_CAST,
      typeOperand = type,
      argument = nullChecked,
    )
  }

  /**
   * @return the [IrClass] behind [type] if it is a non-nullable `@JvmInline value class`, or
   *   `null`. Nullable ones are [unboxedNullableValueClassOrNull]'s; multi-field value classes have
   *   no single underlying type the dispatch facade could return.
   */
  private fun nonNullableValueClassOrNull(type: IrType): IrClass? {
    if (type.isMarkedNullable()) return null
    val cls = type.classOrNull?.owner ?: return null
    if (!cls.isValue) return null
    // Multi-field value classes have a MultiFieldValueClassRepresentation and do not lower to a
    // single underlying value, so the single-argument constructor bridge does not fit.
    if (cls.valueClassRepresentation !is InlineClassRepresentation<*>) return null
    return cls
  }

  /**
   * The value class behind a nullable [type] that the JVM still passes unboxed, or `null`.
   *
   * `InlineClassAbi.unboxType` keeps `Vc?` as its underlying type when that type, unwrapped through
   * nested value classes, is a non-null reference: `ItemId?` over `String` is a `String` that is
   * null for null. Over a primitive or a nullable type it stays boxed. The interpreted body returns
   * the post-lowering `String`, which the plain `as ItemId?` cast would reject. JVM only, since that
   * is the lowering this mirrors.
   */
  private fun unboxedNullableValueClassOrNull(type: IrType): IrClass? {
    if (!type.isMarkedNullable() || !pluginContext.platform.isJvm()) return null
    val cls = nonNullableValueClassOrNull(type.makeNotNull()) ?: return null
    var underlying = underlyingTypeOf(cls)
    while (true) {
      underlying = underlyingTypeOf(nonNullableValueClassOrNull(underlying) ?: break)
    }
    // As `unboxType` does, a non-null type parameter is judged by its erased upper bound.
    if (!underlying.isNullable() && underlying.isTypeParameter()) underlying = underlying.erasedUpperBound.defaultType
    if (underlying.isNullable() || underlying.isPrimitiveType()) return null
    return cls
  }

  private fun underlyingTypeOf(valueClass: IrClass): IrType =
    (valueClass.valueClassRepresentation as InlineClassRepresentation<*>).underlyingType as IrType

  /**
   * Builds `MyValueClass(dispatchCall as <underlying>)`, which InlineClassLowering turns into the
   * unboxed return the JVM signature expects. Nested value classes recurse
   * (`Color(ULong(call as Long))`), because the facade returns the innermost boxed value.
   *
   * A value class whose constructor this code cannot call goes through [boxValueClassFn] instead: a private
   * constructor from another module is not even in the IR (`KeyboardType`, `ImeAction`, #35), and
   * its `constructor-impl` is private. The runtime boxes the value with the class's public `box-impl`, and the
   * cast lowers to a `CHECKCAST` and the public `unbox-impl`.
   */
  private fun buildValueClassBox(
    valueClass: IrClass,
    boxedType: IrType,
    dispatchCall: IrExpression,
    enclosingFn: IrSimpleFunction,
  ): IrExpression {
    if (!constructorBridgeUsable(valueClass)) {
      val box = boxValueClassFn
        ?: error(
          "Value class ${valueClass.name} has no constructor ${enclosingFn.name}'s dispatch return can call, and " +
            "the interpreter-runtime on the classpath has no Interpreter.boxValueClass. Align interpreter-runtime " +
            "with the plugin version.",
        )
      val builder = DeclarationIrBuilder(pluginContext, enclosingFn.symbol)
      val boxed = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, box).apply {
        arguments[0] = builder.irGetObject(interpreterObject)
        arguments[1] = dispatchCall
        // A class literal has no type arguments, so it is built on the star-projected type, as for a source `X::class`.
        val erased = valueClass.symbol.starProjectedType
        arguments[2] = IrClassReferenceImpl(
          SYNTHETIC_OFFSET,
          SYNTHETIC_OFFSET,
          pluginContext.irBuiltIns.kClassClass.typeWith(erased),
          valueClass.symbol,
          erased,
        )
      }
      return builder.irAs(boxed, boxedType)
    }
    val primaryCtor = valueClass.primaryConstructor!!
    // The primary constructor of a `@JvmInline value class` has exactly one regular parameter,
    // whose type InlineClassLowering treats as the underlying type.
    val underlyingParam = primaryCtor.parameters.firstOrNull { it.kind == IrParameterKind.Regular }
      ?: error(
        "Value class ${valueClass.name} primary constructor has no regular " +
          "value parameter — unexpected shape.",
      )
    val underlyingType = underlyingParam.type
    // `fromSymbolOwner` sizes `arguments` to the constructor's parameter list; the cast result goes
    // into the regular parameter's slot.
    val ctorCall = IrConstructorCallImpl.fromSymbolOwner(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      type = boxedType,
      constructorSymbol = primaryCtor.symbol,
    )
    val argIndex = primaryCtor.parameters.indexOf(underlyingParam)
    // For a nested value class, recurse so only the leaf (non-value-class) type is cast.
    val nestedValueClass = nonNullableValueClassOrNull(underlyingType)
    ctorCall.arguments[argIndex] = if (nestedValueClass != null) {
      buildValueClassBox(nestedValueClass, underlyingType, dispatchCall, enclosingFn)
    } else {
      DeclarationIrBuilder(pluginContext, enclosingFn.symbol).run {
        // Same arity-probe carve-out as the ordinary return: a value class may wrap a function type
        // (`value class Slot(val content: @Composable (A, B) -> Unit)`).
        irDispatchResultAs(dispatchCall, underlyingType)
      }
    }
    return ctorCall
  }

  /**
   * Packs every parameter of [fn], in declaration order, into one `Array<Any?>` via
   * `kotlin.arrayOf(...)`. Not the receiver of a [JvmDescriptors.isJvmStaticInObject] member: its sibling copy is
   * static, like the method kotlinc emits, so a receiver here would land in the copy's first parameter.
   */
  private fun buildArgsArray(fn: IrSimpleFunction): IrExpression {
    val staticInObject = JvmDescriptors.isJvmStaticInObject(fn)
    return buildArrayOf(
      fn.parameters
        .filterNot { staticInObject && it.kind == IrParameterKind.DispatchReceiver }
        .map { param -> DeclarationIrBuilder(pluginContext, fn.symbol).irGet(param) },
    )
  }

  /** `kotlin.arrayOf<Any?>(<elements...>)`. */
  private fun buildArrayOf(elements: List<IrExpression>): IrExpression {
    val anyNType = pluginContext.irBuiltIns.anyNType
    // Built with IrCallImpl directly so the vararg index is located explicitly.
    return IrCallImpl.fromSymbolOwner(
      startOffset = SYNTHETIC_OFFSET,
      endOffset = SYNTHETIC_OFFSET,
      symbol = arrayOfFn,
    ).apply {
      typeArguments[0] = anyNType
      // arrayOf has a single vararg parameter, the only regular one.
      val varargIndex = symbol.owner.parameters.indexOfFirst { it.kind == IrParameterKind.Regular }
      arguments[varargIndex] = IrVarargImpl(
        startOffset = SYNTHETIC_OFFSET,
        endOffset = SYNTHETIC_OFFSET,
        type = pluginContext.irBuiltIns.arrayClass.typeWith(anyNType),
        varargElementType = anyNType,
        elements = elements,
      )
    }
  }

  /**
   * The replacement for a `super.foo(...)` call in a body copied to an `_INTERP` sibling, which
   * extends `Any` and so cannot `invokespecial` the user's superclass:
   * ```
   * Interpreter.dispatch(<userClassInternalName>,
   *                      "super#<superQualifier internalName>#<name+desc>",
   *                      arrayOf(<receiver>, <args...>)) as <returnType>
   * ```
   * The runtime takes `args[0]` as the receiver and performs the `invokespecial` itself
   * (interpreted, or through `ReflectionArtBridge` and `findSpecial`).
   *
   * @param superCall the super call, after [SiblingBodyRetargeter] ran.
   * @param enclosingFn the `_INTERP` copy containing [superCall].
   * @param userClassInternalName JVM internal name of the original user class.
   */
  fun buildSuperDispatchExpression(
    superCall: IrCall,
    enclosingFn: IrSimpleFunction,
    userClassInternalName: String,
  ): IrExpression {
    val superQualifier = superCall.superQualifierSymbol
      ?: error("buildSuperDispatchExpression: call has no superQualifierSymbol")
    // JVM method resolution walks the supertype chain, so `invokespecial` succeeds even when the
    // source-level superclass only inherits the method (`MainActivity : ComponentActivity` calling
    // `super.onResume()`, declared on `android.app.Activity`). `Lookup.findSpecial` does not walk
    // supertypes and would throw `NoSuchMethodException` for the source-level qualifier, so the key
    // names the class that actually declares the method. The runtime also walks supertypes in
    // `ReflectionArtBridge` as a fallback.
    val calledMethod = superCall.symbol.owner
    val resolvedOwner = resolveDeclaringClass(superQualifier.owner, calledMethod)
      ?: superQualifier.owner // Not found in IR: keep the source-level owner for the runtime walk.
    val ownerInternalName = JvmDescriptors.internalNameOf(resolvedOwner)
      ?: error("super-call qualifier ${resolvedOwner.name} has no JVM internal name")
    // The `super#` key names a member of the real, kotlinc-compiled superclass, so it carries the
    // member's JVM name, not its IR name. They coincide for ordinary functions but never for
    // property accessors (`<get-label>` vs `getLabel`). Siblinged accessors use the JVM name too,
    // so this is the same function the ordinary dispatch key uses; see [JvmDescriptors.jvmNameOf].
    val nameAndDesc = JvmDescriptors.jvmNameAndDescOf(calledMethod)
    val key = "super#$ownerInternalName#$nameAndDesc"
    return DeclarationIrBuilder(pluginContext, enclosingFn.symbol).run {
      val call = IrCallImpl.fromSymbolOwner(
        startOffset = SYNTHETIC_OFFSET,
        endOffset = SYNTHETIC_OFFSET,
        symbol = dispatchFn,
      ).apply {
        arguments[0] = irGetObject(interpreterObject)
        arguments[1] = IrConstImpl.string(
          SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.stringType, userClassInternalName,
        )
        arguments[2] = IrConstImpl.string(
          SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.stringType, key,
        )
        // The super-call's `arguments[0]` is the `this` receiver and the rest are the value
        // arguments, matching the runtime's "args[0] = receiver" contract. `filterNotNull` drops an
        // omitted default argument (`open fun f(x = 1); super.f()` carries a `null` before
        // `DefaultParameterInjector`), which would hand the runtime too few arguments and fail
        // loudly at dispatch. The common shapes (`super.onCreate(b)`, `super.toString()`) pass all
        // arguments.
        arguments[3] = buildArrayOf(superCall.arguments.filterNotNull())
      }
      // Coerce `Any?` to the super-call's declared type. For a `void` super method the runtime
      // returns the `Unit` singleton (`StackInterpreter.dispatchSuperCall`), so `as Unit` does not
      // NPE. Same arity-probe carve-out as the ordinary return, for a super call returning
      // `@Composable (A, B) -> Unit`.
      irDispatchResultAs(call, superCall.type)
    }
  }

  /**
   * The class declaring [method] (by name and regular-parameter count), walking up from
   * [qualifier], or null; the caller then keeps [qualifier] and the runtime's own supertype walk
   * recovers.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun resolveDeclaringClass(qualifier: IrClass, method: IrSimpleFunction): IrClass? {
    val name = method.name
    val arity = method.parameters.count { it.kind == IrParameterKind.Regular }
    var current: IrClass? = qualifier
    while (current != null) {
      // Accessors live under an `IrProperty`, so they must be included or a `super.<property>`
      // callee never matches and a multi-level chain keeps a qualifier that does not declare the
      // property. Matching uses the IR name (`<get-label>`).
      val declared = current.declarations.asSequence()
        .flatMap { d ->
          when (d) {
            is IrSimpleFunction -> sequenceOf(d)
            is IrProperty -> sequenceOf(d.getter, d.setter).filterNotNull()
            else -> emptySequence()
          }
        }
        .any { it.name == name && it.parameters.count { p -> p.kind == IrParameterKind.Regular } == arity }
      if (declared) return current
      // `superTypes` includes interfaces; `invokespecial` resolution only needs the superclass
      // chain.
      current = current.superTypes
        .mapNotNull { it.classOrNull?.owner }
        .firstOrNull { !it.isInterface }
    }
    return null
  }

  internal companion object {
    private val INTERPRETER_RUNTIME_PKG: FqName =
      FqName("com.skydoves.compose.hotswan.interpreter.runtime")

    private val INTERPRETER_OBJECT_CLASS_ID: ClassId =
      ClassId(INTERPRETER_RUNTIME_PKG, Name.identifier("Interpreter"))

    private val DISPATCH_CALLABLE_ID: CallableId = CallableId(
      packageName = INTERPRETER_RUNTIME_PKG,
      className = FqName("Interpreter"),
      callableName = Name.identifier("dispatch"),
    )

    private val DISPATCH_READY_CALLABLE_ID: CallableId = CallableId(
      packageName = INTERPRETER_RUNTIME_PKG,
      className = FqName("Interpreter"),
      callableName = Name.identifier("dispatchReady"),
    )

    private val BOX_VALUE_CLASS_CALLABLE_ID: CallableId = CallableId(
      packageName = INTERPRETER_RUNTIME_PKG,
      className = FqName("Interpreter"),
      callableName = Name.identifier("boxValueClass"),
    )

    private val ARRAY_OF_CALLABLE_ID: CallableId = CallableId(
      packageName = FqName("kotlin"),
      callableName = Name.identifier("arrayOf"),
    )
  }
}
