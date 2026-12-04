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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.MethodNode
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Value-class coercion at every native/interpreter crossing.
 *
 * `InlineClassLowering` erases a `@JvmInline value class` (`SessionId(val value: String)`,
 * `Dp(val value: Float)`) to its underlying type, so `fun foo(s: SessionId)` becomes
 * `foo-<hash>(String)` and reflection reports `String` parameters. The interpreter runs pre-lowering
 * descriptors (`(LSessionId;)V`) and pushes the boxed instance, so `Constructor.newInstance` or
 * `MethodHandle.invokeWithArguments` would fail with "argument N has type java.lang.String, got
 * SessionId". In the other direction, a native method declared to return `SessionId` actually
 * returns `String`, and the caller's next `CHECKCAST LSessionId;` would fail.
 *
 *  - [unboxArgsForNative]: coerces an argument array to a native method's `parameterTypes`,
 *    allocating only when some argument needs it.
 *  - [unboxArgFor]: the single-argument form.
 *  - [boxReturnFor]: wraps a native return value when the interpreter expects a value class.
 *  - [bindStubArgs]: unwraps the boxes a dispatch stub passes to the post-lowering method it
 *    resolved to.
 *
 * Reflective lookups (`@JvmInline` check, `unbox-impl`, `box-impl`) are memoized per class, and
 * non-value-class traffic exits before any reflection. Nested value classes are unboxed in a loop
 * and boxed recursively through the single field's type. Nulls pass through unchanged: a nullable
 * value-class parameter stays boxed after lowering.
 */
internal object ValueClassCoercion {

  private val isJvmInlineCache = ConcurrentHashMap<Class<*>, Boolean>()
  private val unboxImplCache = ConcurrentHashMap<Class<*>, Method>()
  private val boxImplCache = ConcurrentHashMap<Class<*>, Method>()

  /** Sentinel in `unboxImplCache` / `boxImplCache`: the class has no such method. */
  private val NO_METHOD: Method = Any::class.java.getMethod("hashCode")

  /**
   * Coerces [args] so each entry matches the native type at the same index of [parameterTypes].
   * Returns [args] itself when nothing needs coercion, else a new array with value-class boxes
   * unwrapped.
   *
   * Requires `args.size == parameterTypes.size`. A `MethodHandle` whose `type().parameterArray()`
   * includes the receiver at `[0]` must have that entry stripped first.
   */
  fun unboxArgsForNative(args: Array<Any?>, parameterTypes: Array<Class<*>>): Array<Any?> {
    if (args.size != parameterTypes.size) return args
    // Scan first, so the common no-coercion case allocates nothing.
    var needsCopy = false
    for (i in args.indices) {
      if (needsUnbox(args[i], parameterTypes[i])) {
        needsCopy = true
        break
      }
    }
    if (!needsCopy) return args
    val out = arrayOfNulls<Any>(args.size)
    for (i in args.indices) {
      out[i] = unboxArgFor(args[i], parameterTypes[i])
    }
    return out
  }

  /**
   * Unboxes a value-class [arg] to match [expectedNativeType]. Returns [arg] unchanged when it already
   * matches or when no value-class chain leads to the expected type, so a real type mismatch keeps
   * the native error.
   */
  fun unboxArgFor(arg: Any?, expectedNativeType: Class<*>): Any? {
    if (arg == null) return null
    if (matchesNativeType(arg, expectedNativeType)) return arg
    val cls = arg.javaClass
    if (!isJvmInlineValueClass(cls)) return arg
    // Call `unbox-impl` until the result matches or is no longer a value class.
    var cur: Any? = arg
    var curCls: Class<*> = cls
    while (curCls != expectedNativeType && isJvmInlineValueClass(curCls)) {
      val m = unboxImplCache.getOrPut(curCls) {
        runCatching { curCls.getDeclaredMethod("unbox-impl").apply { isAccessible = true } }
          .getOrNull() ?: NO_METHOD
      }
      if (m === NO_METHOD) return arg // no unbox path: let the native call surface its own error.
      val next = m.invoke(cur)
      if (next == null) return null
      if (matchesNativeType(next, expectedNativeType)) return next
      cur = next
      curCls = next.javaClass
    }
    return cur
  }

  /**
   * Wraps a native [value] into [expectedInterpType]'s boxed form. Returns [value] unchanged when
   * [expectedInterpType] is not a value class or [value] is already an instance of it. When the value
   * class wraps another value class, boxes into that intermediate type first.
   */
  fun boxReturnFor(value: Any?, expectedInterpType: Class<*>): Any? {
    if (value == null) return null
    if (expectedInterpType.isInstance(value)) return value
    if (!isJvmInlineValueClass(expectedInterpType)) return value
    // The single instance field's type is the one-level underlying type; box into it first when it
    // is itself a value class.
    val nextType = singleNonStaticFieldType(expectedInterpType) ?: return value
    val intermediate = if (nextType != value.javaClass && isJvmInlineValueClass(nextType)) {
      boxReturnFor(value, nextType)
    } else {
      value
    }
    val boxImpl = boxImplCache.getOrPut(expectedInterpType) {
      runCatching {
        // `box-impl` is a static factory taking the underlying type, which may be primitive;
        // `nextType` from the field already is the exact class `getDeclaredMethod` needs.
        expectedInterpType.getDeclaredMethod("box-impl", nextType).apply { isAccessible = true }
      }.getOrNull() ?: NO_METHOD
    }
    if (boxImpl === NO_METHOD) return value
    return boxImpl.invoke(null, intermediate)
  }

  /**
   * [valueClass] around `null` when its `box-impl` takes a reference (a class over a nullable reference type, at any
   * nesting depth), else `null`.
   */
  fun boxNull(valueClass: Class<*>): Any? {
    val boxImpl = valueClass.declaredMethods.firstOrNull {
      it.name == "box-impl" && Modifier.isStatic(it.modifiers) && it.parameterCount == 1
    } ?: return null
    if (boxImpl.parameterTypes[0].isPrimitive) return null
    boxImpl.isAccessible = true
    return boxImpl.invoke(null, null)
  }

  /**
   * Binds a dispatch stub's [args] to the interpreted [method] its key [nameAndDesc] resolved to.
   *
   * The stub is built before `InlineClassLowering`: its key spells a value-class parameter `L<Vc>;`
   * and its `arrayOf(...)` boxes the value, while [method] is post-lowering and declares the
   * underlying type (`ItemId` over `String` is `Ljava/lang/String;`). Left boxed, the value reaches
   * the body as a `String` local that is not a `String`. So wherever the two descriptors differ, the
   * box is unwrapped to [method]'s type; where they agree (`Any`, a nullable primitive-underlying
   * value class) the box is what the body expects. Returns [args] itself when nothing changes.
   */
  fun bindStubArgs(nameAndDesc: String, method: MethodNode, args: Array<Any?>): Array<Any?> {
    if (nameAndDesc.endsWith(method.desc)) return args
    val keyDesc = nameAndDesc.substring(nameAndDesc.indexOf('('))
    val wanted = Descriptors.parseParameterDescriptors(keyDesc)
    val declared = Descriptors.parseParameterDescriptors(method.desc)
    val receiverSlots = if ((method.access and Opcodes.ACC_STATIC) != 0) 0 else 1
    if (wanted.size != declared.size || args.size != receiverSlots + declared.size) return args
    var out = args
    for (i in declared.indices) {
      if (wanted[i] == declared[i]) continue
      val raw = args[receiverSlots + i]
      val bound = unboxToDescriptor(raw, declared[i])
      if (bound !== raw) {
        if (out === args) out = args.copyOf()
        out[receiverSlots + i] = bound
      }
    }
    return out
  }

  /**
   * Unwraps the value-class box [arg] level by level until it has the JVM type [desc], judged by
   * each `unbox-impl`'s declared return type rather than the runtime class, so a `List` underlying
   * holding an `ArrayList` still matches. Returns [arg] unchanged when it is not a box or no level
   * has that type, so a real mismatch keeps its own error.
   */
  fun unboxToDescriptor(arg: Any?, desc: String): Any? {
    var cur: Any = arg ?: return null
    while (isJvmInlineValueClass(cur.javaClass)) {
      if (desc == Type.getDescriptor(cur.javaClass)) return cur
      val unbox = unboxImplOrNull(cur.javaClass) ?: return arg
      val next = unbox.invoke(cur)
      if (desc == Type.getDescriptor(unbox.returnType)) return next
      cur = next ?: return arg
    }
    return arg
  }

  private fun unboxImplOrNull(cls: Class<*>): Method? {
    val m = unboxImplCache.getOrPut(cls) {
      runCatching { cls.getDeclaredMethod("unbox-impl").apply { isAccessible = true } }.getOrNull() ?: NO_METHOD
    }
    return m.takeUnless { it === NO_METHOD }
  }

  /**
   * True if [cls] is annotated `@kotlin.jvm.JvmInline`, or, when that annotation cannot be loaded
   * (for example after minification), declares a static `box-impl` returning itself. Memoized.
   */
  fun isJvmInlineValueClass(cls: Class<*>): Boolean = isJvmInlineCache.getOrPut(cls) {
    val annotationLoaded = runCatching {
      @Suppress("UNCHECKED_CAST")
      Class.forName("kotlin.jvm.JvmInline", false, cls.classLoader ?: ClassLoader.getSystemClassLoader())
        as Class<out Annotation>
    }.getOrNull()
    if (annotationLoaded != null && cls.isAnnotationPresent(annotationLoaded)) {
      return@getOrPut true
    }
    // Fallback: a value class declares its own static `box-impl` returning the class itself.
    cls.declaredMethods.any { m ->
      m.name == "box-impl" && Modifier.isStatic(m.modifiers) && m.returnType == cls
    }
  }

  // ─── helpers ──────────────────────────────────────────────────────────────

  /**
   * Whether boxed [arg] already satisfies the native [expectedNativeType]: by `isInstance`, or as the
   * wrapper of a primitive parameter (`int` accepts `Integer`).
   */
  private fun matchesNativeType(arg: Any, expectedNativeType: Class<*>): Boolean {
    if (expectedNativeType.isInstance(arg)) return true
    if (!expectedNativeType.isPrimitive) return false
    // Reflective calls accept the wrapper for a primitive parameter.
    return when (expectedNativeType) {
      java.lang.Integer.TYPE -> arg is Int
      java.lang.Long.TYPE -> arg is Long
      java.lang.Float.TYPE -> arg is Float
      java.lang.Double.TYPE -> arg is Double
      java.lang.Boolean.TYPE -> arg is Boolean
      java.lang.Byte.TYPE -> arg is Byte
      java.lang.Short.TYPE -> arg is Short
      java.lang.Character.TYPE -> arg is Char
      else -> false
    }
  }

  /** Whether this argument needs coercion; used by the scan in [unboxArgsForNative]. */
  private fun needsUnbox(arg: Any?, expectedNativeType: Class<*>): Boolean {
    if (arg == null) return false
    if (matchesNativeType(arg, expectedNativeType)) return false
    // Only value-class instances are rewritten; any other mismatch keeps its native error.
    return isJvmInlineValueClass(arg.javaClass)
  }

  /**
   * The type of [cls]'s single instance field (a value class has exactly one), or null when malformed,
   * in which case the caller leaves the value unboxed.
   */
  private fun singleNonStaticFieldType(cls: Class<*>): Class<*>? {
    val fields = cls.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
    if (fields.size != 1) return null
    return fields[0].type
  }
}
