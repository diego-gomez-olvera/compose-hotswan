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

import org.jetbrains.kotlin.backend.jvm.ir.getJvmNameFromAnnotation
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.declarations.IrAnnotationContainer
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.isArray
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isByte
import org.jetbrains.kotlin.ir.types.isChar
import org.jetbrains.kotlin.ir.types.isDouble
import org.jetbrains.kotlin.ir.types.isFloat
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.isShort
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.parentClassOrNull
import org.jetbrains.kotlin.load.java.JvmAbi

/**
 * JVM descriptor and internal-name utilities for the dispatch rewrite. The emitted
 * `Interpreter.dispatch(internalName, nameAndDesc, args)` bakes these strings into the stub, and
 * the interpreter looks them up with `findInterpretedClass` and
 * `InterpretedClass.findDeclaredMethod`, so they must match exactly what kotlinc and the Compose
 * lowering emit.
 *
 * Handles primitives, `Unit`, nullable primitives (boxed), reference types and arrays; type
 * parameters erase to `Ljava/lang/Object;`. See [jvmNameOf] and [superDispatchKeyResolves] for name
 * mangling.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal object JvmDescriptors {

  /**
   * Primitive-array stdlib classes (`kotlin.IntArray`, ...) to their JVM array descriptor.
   * `IrType.isArray()` is `true` only for `kotlin.Array<T>`, so without this map primitive arrays
   * would fall through to the reference branch and emit `Lkotlin/IntArray;`.
   */
  private val PRIMITIVE_ARRAY_FQN_TO_DESCRIPTOR: Map<String, String> = mapOf(
    "kotlin.BooleanArray" to "[Z",
    "kotlin.ByteArray" to "[B",
    "kotlin.CharArray" to "[C",
    "kotlin.ShortArray" to "[S",
    "kotlin.IntArray" to "[I",
    "kotlin.LongArray" to "[J",
    "kotlin.FloatArray" to "[F",
    "kotlin.DoubleArray" to "[D",
  )

  /**
   * Primitive FQN to boxed descriptor, for nullable primitives. Matched by FQN because
   * `IrType.isInt()` and friends are false for `Int?`, which would otherwise emit the invalid
   * `Lkotlin/Int;`.
   */
  private val PRIMITIVE_FQN_TO_BOXED: Map<String, String> = mapOf(
    "kotlin.Boolean" to "Ljava/lang/Boolean;",
    "kotlin.Byte" to "Ljava/lang/Byte;",
    "kotlin.Char" to "Ljava/lang/Character;",
    "kotlin.Short" to "Ljava/lang/Short;",
    "kotlin.Int" to "Ljava/lang/Integer;",
    "kotlin.Long" to "Ljava/lang/Long;",
    "kotlin.Float" to "Ljava/lang/Float;",
    "kotlin.Double" to "Ljava/lang/Double;",
  )

  /**
   * Kotlin class FQN to JVM internal name where they differ
   * (<https://kotlinlang.org/docs/java-interop.html#mapped-types>). Primitives, arrays and function
   * types are handled separately.
   */
  private val KOTLIN_TO_JVM_INTERNAL_NAMES: Map<String, String> = mapOf(
    "kotlin.Any" to "java/lang/Object",
    "kotlin.String" to "java/lang/String",
    "kotlin.CharSequence" to "java/lang/CharSequence",
    "kotlin.Throwable" to "java/lang/Throwable",
    "kotlin.Number" to "java/lang/Number",
    "kotlin.Comparable" to "java/lang/Comparable",
    "kotlin.Enum" to "java/lang/Enum",
    "kotlin.Annotation" to "java/lang/annotation/Annotation",
    "kotlin.Cloneable" to "java/lang/Cloneable",
    "kotlin.Nothing" to "java/lang/Void",
    // Iterable / collections
    "kotlin.Iterable" to "java/lang/Iterable",
    "kotlin.collections.Iterable" to "java/lang/Iterable",
    "kotlin.collections.MutableIterable" to "java/lang/Iterable",
    "kotlin.collections.Collection" to "java/util/Collection",
    "kotlin.collections.MutableCollection" to "java/util/Collection",
    "kotlin.collections.List" to "java/util/List",
    "kotlin.collections.MutableList" to "java/util/List",
    "kotlin.collections.Set" to "java/util/Set",
    "kotlin.collections.MutableSet" to "java/util/Set",
    "kotlin.collections.Map" to "java/util/Map",
    "kotlin.collections.MutableMap" to "java/util/Map",
    "kotlin.collections.Map.Entry" to "java/util/Map\$Entry",
    "kotlin.collections.MutableMap.MutableEntry" to "java/util/Map\$Entry",
    "kotlin.collections.Iterator" to "java/util/Iterator",
    "kotlin.collections.MutableIterator" to "java/util/Iterator",
    "kotlin.collections.ListIterator" to "java/util/ListIterator",
    "kotlin.collections.MutableListIterator" to "java/util/ListIterator",
  )

  /**
   * The JVM internal name of [cls] (`com/example/Outer$Inner`), used as `internalName` in
   * [Interpreter.dispatch]. Nested classes are joined with `$` (JVMS 4.2.1), so the parent chain is
   * walked. Null without an FQN (local and anonymous classes).
   */
  fun internalNameOf(cls: IrClass): String? {
    // Collect the chain outer to inner so segments can be joined with `$`.
    val classChain = ArrayDeque<IrClass>()
    var current: IrClass? = cls
    while (current != null) {
      classChain.addFirst(current)
      current = current.parentClassOrNull
    }
    // The outermost class's package is the package of the whole chain.
    val outer = classChain.first()
    val outerFqn = outer.fqNameWhenAvailable?.asString() ?: return null
    val packageInternalName = outerFqn.substringBeforeLast('.', "").replace('.', '/')
    val classSegments = classChain.map { it.name.asString() }
    val classPath = classSegments.joinToString("\$")
    return if (packageInternalName.isEmpty()) classPath else "$packageInternalName/$classPath"
  }

  /**
   * The method name plus JVM descriptor (`bar(I)V`) for [fn] with the IR name. Parameters
   * contribute in [IrSimpleFunction.parameters] order, except the dispatch receiver, which is the
   * implicit `this` and never in a descriptor, even though [DispatchBodyBuilder.buildArgsArray]
   * packs it into `args[0]` (except for [isJvmStaticInObject], which has none).
   *
   * @return `nameAndDesc` such as `"bar(I)V"` or `"helper(Ljava/lang/String;)Ljava/lang/String;"`.
   */
  fun nameAndDescOf(fn: IrSimpleFunction): String {
    val sb = StringBuilder()
    sb.append(fn.name.asString())
    sb.append('(')
    for (param in fn.parameters) {
      // The dispatch receiver is the implicit `this` and never part of a descriptor.
      if (param.kind == IrParameterKind.DispatchReceiver) continue
      sb.append(typeDescriptorOf(param.type))
    }
    sb.append(')')
    sb.append(returnDescriptorOf(fn.returnType))
    return sb.toString()
  }

  /**
   * Whether kotlinc compiles [fn] as a static method with no instance twin: a `@JvmStatic` member of a non-companion
   * object, the annotation on the function or on its property (kotlinc's `isJvmStaticInObject`). Its body reads `this`
   * as the object's `INSTANCE`, and every call, the dispatch stub's included, passes no receiver (#48).
   * Test-only A/B: `-Dhotswan.test.jvmStaticInObject=false` copies such a member as an instance method again.
   */
  fun isJvmStaticInObject(fn: IrSimpleFunction): Boolean {
    if (System.getProperty("hotswan.test.jvmStaticInObject") == "false") return false
    val owner = fn.parent as? IrClass ?: return false
    if (owner.kind != ClassKind.OBJECT || owner.isCompanion) return false
    fun IrAnnotationContainer.jvmStatic() = annotationsCompat.any { it.type.classFqName?.asString() == JVM_STATIC_FQN }
    return fn.jvmStatic() || fn.correspondingPropertySymbol?.owner?.jvmStatic() == true
  }

  private const val JVM_STATIC_FQN: String = "kotlin.jvm.JvmStatic"

  /**
   * `true` if a `super#...#${jvmNameAndDescOf(fn)}` key resolves at runtime, on the interpreted
   * path (the `_INTERP` sibling) or the ART path (`findSpecial` on the real class). When it would
   * not, the caller leaves the call to K2's `SyntheticAccessorLowering`, whose `access$...`
   * accessor gets the mangling right (`CtorHelperTransformer`, see
   * `ClassSplitter.copyConstructorsAsStaticHelpers`).
   *
   * Unresolvable: value-class signatures (both real and sibling names are mangled, `make-I4z7-u8`),
   * and `internal` property accessors (ART name `getSecret$module`; the sibling carries the plain
   * name only when the superclass's accessor was itself siblinged, which this cannot see).
   * Resolvable: `internal fun` and `@JvmName` functions (the sibling keeps the IR name) and
   * `super<Iface>.f()` with a default body. A false `false` costs nothing; a false `true` is a
   * `NoSuchMethodError`, so widen only with evidence.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  fun superDispatchKeyResolves(fn: IrSimpleFunction): Boolean {
    // A value class anywhere in the signature mangles the name (`-<hash>`) and unboxes the
    // descriptor, on the real class and on the sibling alike, so neither path can match.
    val types = fn.parameters.map { it.type } + fn.returnType
    if (types.any { it.classOrNull?.owner?.isValue == true }) return false
    // An explicit @JvmName is the exact JVM name.
    if (fn.getJvmNameFromAnnotation() != null) return true
    // An `internal` property accessor: ART mangles it to `getX$module`, and the interpreted path
    // only carries it when the superclass's accessor was itself siblinged, which this cannot
    // determine. (An `internal` ordinary function is fine; see the KDoc.)
    val property = fn.correspondingPropertySymbol?.owner ?: return true
    return fn.visibility != DescriptorVisibilities.INTERNAL &&
      property.visibility != DescriptorVisibilities.INTERNAL
  }

  /**
   * The one method name every HotSwan artifact uses for [fn]: its copy on the `_INTERP` sibling,
   * its ordinary dispatch key, and its `super#` key (which `ReflectionArtBridge`'s `findSpecial`
   * resolves against the real class by JVM name). Custom-bodied accessors are siblinged under this
   * name (`ClassSplitter.copyMethodsToSibling`), and `ClassFileAsmUtils` adds JVM-named accessors
   * to the merged `.bytes`, so one spelling serves every path; the IR spelling `<get-x>` would
   * match none.
   *
   * Only accessors change: `<get-x>` to `getX`, `<set-x>` to `setX`, `<get-isVisible>` to
   * `isVisible` (via the compiler's [JvmAbi]), and `@get:JvmName` / `@set:JvmName` / `@JvmName`. An
   * ordinary function keeps its IR name, even `internal fun f()` (the sibling copy is `PUBLIC` and
   * stays `f`) and `@JvmName("renamed") fun f()` (annotations are not copied). `internal` accessor
   * mangling and value-class mangling are not modelled; the sibling is mangled by the same
   * lowering, and the runtime's `findDeclaredMethod` tolerates value-class mangling. Pinned by
   * `SuperDispatchKeyNameTest` and `AccessorSiblingTest`.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  fun jvmNameOf(fn: IrSimpleFunction): String {
    val property = fn.correspondingPropertySymbol?.owner ?: return fn.name.asString()
    return fn.getJvmNameFromAnnotation()
      ?: run {
        val propertyName = property.name.asString()
        when (fn.symbol) {
          property.setter?.symbol -> JvmAbi.setterName(propertyName)
          property.getter?.symbol -> JvmAbi.getterName(propertyName)
          // Neither accessor slot points back here (a fake override, or a shape the frontend did
          // not link): keep the IR name rather than guess.
          else -> fn.name.asString()
        }
      }
  }

  /**
   * [jvmNameOf] plus the JVM descriptor: the string every dispatch key carries (the ordinary key
   * and the `super#...#` key). [nameAndDescOf] (IR spelling) must never reach a dispatch key, since
   * `<get-x>` is not a legal JVM method name.
   */
  fun jvmNameAndDescOf(fn: IrSimpleFunction): String {
    val irName = fn.name.asString()
    val jvmName = jvmNameOf(fn)
    if (jvmName == irName) return nameAndDescOf(fn)
    return jvmName + nameAndDescOf(fn).substring(irName.length)
  }

  /** The JVM return-type descriptor: [typeDescriptorOf], except that `Unit` maps to `V`. */
  private fun returnDescriptorOf(type: IrType): String =
    if (type.isUnit() && !type.isMarkedNullable()) "V" else typeDescriptorOf(type)

  /**
   * Maps a Kotlin class FQN to its JVM internal name, as kotlinc does at emission
   * (<https://kotlinlang.org/docs/java-interop.html#mapped-types>); `kotlin.FunctionN` (0..22) maps
   * to `kotlin/jvm/functions/FunctionN`.
   */
  private fun mapKotlinToJvmInternalName(kotlinFqn: String): String {
    KOTLIN_TO_JVM_INTERNAL_NAMES[kotlinFqn]?.let { return it }
    // Function0..Function22 map to kotlin/jvm/functions/FunctionN.
    val functionArity = parseFunctionArity(kotlinFqn)
    if (functionArity != null) {
      return "kotlin/jvm/functions/Function$functionArity"
    }
    return kotlinFqn.replace('.', '/')
  }

  /** @return N if [kotlinFqn] is `kotlin.FunctionN` for N in 0..22, else `null`. */
  private fun parseFunctionArity(kotlinFqn: String): Int? {
    val arityString = kotlinFqn.removePrefix("kotlin.Function").takeIf { it != kotlinFqn } ?: return null
    val n = arityString.toIntOrNull() ?: return null
    return n.takeIf { it in 0..22 }
  }

  /**
   * The JVM field descriptor for [type]: a letter for non-nullable primitives, the boxed wrapper
   * for nullable ones, `L<internalName>;` for references, and `[` plus the boxed component for
   * arrays (`Array<Int>` is `[Ljava/lang/Integer;`). Primitive arrays are matched by FQN, since
   * [IrType.isArray] only matches `kotlin.Array<T>`.
   */
  private fun typeDescriptorOf(type: IrType): String {
    // Primitive arrays lower to JVM primitive arrays directly; matched by FQN because
    // IrType.isArray() only matches `kotlin.Array<T>`.
    val classFqn = type.classOrNull?.owner?.fqNameWhenAvailable?.asString()
    PRIMITIVE_ARRAY_FQN_TO_DESCRIPTOR[classFqn]?.let { return it }

    // Nullable primitives box to their wrapper. Checked by FQN before the non-null-strict `isX()`
    // branches below (see [PRIMITIVE_FQN_TO_BOXED]).
    if (type.isMarkedNullable() && classFqn != null) {
      PRIMITIVE_FQN_TO_BOXED[classFqn]?.let { return it }
    }

    return when {
      // Non-nullable primitives map to a single letter.
      type.isBoolean() && !type.isMarkedNullable() -> "Z"
      type.isByte() && !type.isMarkedNullable() -> "B"
      type.isChar() && !type.isMarkedNullable() -> "C"
      type.isShort() && !type.isMarkedNullable() -> "S"
      type.isInt() && !type.isMarkedNullable() -> "I"
      type.isLong() && !type.isMarkedNullable() -> "J"
      type.isFloat() && !type.isMarkedNullable() -> "F"
      type.isDouble() && !type.isMarkedNullable() -> "D"
      // Nullable primitives are handled above via [PRIMITIVE_FQN_TO_BOXED].
      // Unit as a value type (parameter or field, not return) is the kotlin.Unit class.
      type.isUnit() -> "Lkotlin/Unit;"
      // kotlin.Array<T>: recurse on the boxed component (`Array<Int>` is `[Ljava/lang/Integer;`).
      type.isArray() -> {
        val componentType = (type as? IrSimpleType)
          ?.arguments
          ?.firstOrNull()
          ?.let { (it as? IrTypeProjection)?.type }
        if (componentType != null) {
          "[" + boxedDescriptorOf(componentType)
        } else {
          "[Ljava/lang/Object;"
        }
      }
      // Reference type: Lpkg/Name; (Lpkg/Outer$Inner; for nested classes).
      else -> {
        val irClass = type.classOrNull?.owner
        if (irClass != null) {
          // Stdlib mapping first, then `internalNameOf`, which joins nested classes with `$`.
          val classFqn = irClass.fqNameWhenAvailable?.asString()
          val stdlibInternal = classFqn?.let { fqn ->
            KOTLIN_TO_JVM_INTERNAL_NAMES[fqn]
              ?: parseFunctionArity(fqn)?.let { "kotlin/jvm/functions/Function$it" }
          }
          val jvmInternalName = stdlibInternal
            ?: internalNameOf(irClass)
            ?: classFqn?.replace('.', '/') // Last-resort top-level fallback.
          if (jvmInternalName != null) "L$jvmInternalName;" else "Ljava/lang/Object;"
        } else {
          // Unknown or erased type parameter: Object.
          "Ljava/lang/Object;"
        }
      }
    }
  }

  /**
   * Like [typeDescriptorOf] but boxes any primitive, for generic-array components: an `Array<T>`
   * element is always a reference, so kotlinc emits `Array<Int>` as `[Ljava/lang/Integer;`.
   */
  private fun boxedDescriptorOf(type: IrType): String = when {
    type.isBoolean() -> "Ljava/lang/Boolean;"
    type.isByte() -> "Ljava/lang/Byte;"
    type.isChar() -> "Ljava/lang/Character;"
    type.isShort() -> "Ljava/lang/Short;"
    type.isInt() -> "Ljava/lang/Integer;"
    type.isLong() -> "Ljava/lang/Long;"
    type.isFloat() -> "Ljava/lang/Float;"
    type.isDouble() -> "Ljava/lang/Double;"
    else -> typeDescriptorOf(type)
  }
}
