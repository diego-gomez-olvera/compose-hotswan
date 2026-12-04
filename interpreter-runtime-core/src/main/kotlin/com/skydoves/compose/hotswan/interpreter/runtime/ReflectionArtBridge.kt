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

import org.objectweb.asm.Opcodes.INVOKEINTERFACE
import org.objectweb.asm.Opcodes.INVOKESPECIAL
import org.objectweb.asm.Opcodes.INVOKESTATIC
import org.objectweb.asm.Opcodes.INVOKEVIRTUAL
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap

/**
 * Default [ArtBridge] implementation. Resolves ART-side methods, fields and classes through
 * `java.lang.invoke.MethodHandles` and caches every lookup under descriptor-string keys.
 *
 * This is the only path from the interpreter to ART. Callers pass and receive boxed values;
 * `MethodHandle.invokeWithArguments` unboxes and boxes primitives per the handle's `MethodType`.
 *
 * Lookup choice:
 *   - INVOKEVIRTUAL / INVOKEINTERFACE: `findVirtual`.
 *   - INVOKESTATIC: `findStatic`.
 *   - INVOKESPECIAL on `<init>`: `findConstructor`.
 *   - INVOKESPECIAL on any other method (`super.foo()` resolving to an ART supertype, such as an
 *     interpreted Activity override calling `super.onCreate(...)`): `findSpecial` through a
 *     private-access lookup (see [privateAccessLookupIn]). A virtual handle would re-dispatch to the
 *     most-derived override, HotSwan's own stub, and recurse forever, so `findSpecial` is mandatory;
 *     when no private-access lookup can be built the call fails loudly with [IllegalAccessError].
 *
 * Classes resolve against the supplied [classLoader] (the host app's), not this library's.
 */
@InternalHotSwanApi
public class ReflectionArtBridge(
  /**
   * Host app's classloader (typically `activity.classLoader`). Must not be the runtime library's own
   * loader: user code resolves names against the app's class graph (Hilt-generated types and so on).
   */
  private val classLoader: ClassLoader,
  /**
   * API level gating the `MethodHandles.privateLookupIn` super-call route (Android API 33+). `0`
   * means a host or desktop JVM, not an old Android device: the gate only applies to a real device
   * below API 33, like [ArtBridgePlatform.spreaderApiSafe]. Injectable so a JVM test can pin a level.
   */
  private val sdkInt: Int = ArtBridgePlatform.sdkInt,
  /**
   * Builds a private-access [MethodHandles.Lookup] without `MethodHandles.privateLookupIn` (the
   * API 26 to 32 route), or returns `null`. Production uses [PrivateAccessLookup.trustedLookupIn].
   *
   * Injectable because the host JDK cannot exercise this route: JDK 14+ replaced the
   * `Lookup(Class, int)` constructor, so on a test JVM the default is always `null`. The seam lets a
   * unit test supply a working route and check that [privateAccessLookupIn] consults it below API 33.
   */
  private val trustedLookupIn: (Class<*>) -> MethodHandles.Lookup? = ::defaultTrustedLookupIn,
) : ArtBridge {

  private val lookup: MethodHandles.Lookup = MethodHandles.publicLookup()

  private val mhCache = ConcurrentHashMap<MhKey, MethodHandle>()
  private val specialMhCache = ConcurrentHashMap<SpecialMhKey, MethodHandle>()
  private val classCache = ConcurrentHashMap<String, Class<*>>()
  private val fieldCache = ConcurrentHashMap<FieldKey, Field>()

  /**
   * Per-call-site cached spreader handle, `rawHandle.asSpreader(Object[].class, n)`. Calling
   * `spreader.invoke(args)` avoids ART rebuilding the `asType`/spread adapter chain on every
   * `invokeWithArguments(...)`, which dominates an interpreted recompose. [NO_SPREADER] marks a site
   * whose spreader failed to build or failed on first use; it uses `invokeWithArguments` from then on.
   *
   * ART's spreader silently corrupts some shapes, which [isSpreaderUnsafe] and
   * [methodTypeIsSpreaderUnsafe] exclude:
   *
   * 1. Trailing array (any vararg: `listOf([Object;)`, `String.format(String,[Object;)`, ...). ART
   *    re-collects the trailing array when the handle is reshaped, even after `asFixedArity()`, so
   *    `listOf(Color[2])` becomes a one-element list holding the array. No adapter exception is
   *    raised, so the self-heal cannot catch it. Checked on the descriptor string, because the
   *    post-lookup `MethodType` can be generalized and lose the `[T;`.
   * 2. Trailing bare `Ljava/lang/Object;` (`flowOf(Object)`, `throwOnFailure(Object)V`, ...). ART
   *    passes the one-element `Object[]` itself as the `Object` argument (an `Object[]` is an
   *    `Object`, so the type check passes), and the target captures the array.
   * 3. A varargs-collector handle or an arity mismatch: the interpreter has already packed the
   *    trailing array at the call site, so a collector would wrap it again.
   *
   * Excluded sites use `mh.invokeWithArguments(*args)`, which on ART is a separate native transform
   * without these quirks.
   */
  private val spreaderCache = ConcurrentHashMap<MhKey, MethodHandle>()

  private companion object {
    /** Sentinel in [spreaderCache]: this site must use the plain `invokeWithArguments` path. */
    private val NO_SPREADER: MethodHandle =
      MethodHandles.constant(Any::class.java, Any())

    /**
     * The production [trustedLookupIn]. [PrivateAccessLookup] owns the `Lookup(Class, int)` route
     * (the API 26 to 32 way to build a private-access `Lookup`), shared with [InterfaceDefaultInvoker].
     */
    @JvmStatic
    private fun defaultTrustedLookupIn(target: Class<*>): MethodHandles.Lookup? =
      PrivateAccessLookup.trustedLookupIn(target)

    /**
     * Cached-spreader fast path, on by default. To opt out (for example if a new ART quirk appears):
     *  - `-Dhotswan.spreaderCache=false` on a JVM;
     *  - `adb shell setprop debug.hotswan.spreaderCache false` on Android, then restart the app (read
     *    once at class load).
     *
     * Values are case-insensitive; anything other than `false`/`0`/`off`/`no` keeps it on.
     */
    private val SPREADER_ENABLED: Boolean = run {
      val jvm = System.getProperty("hotswan.spreaderCache")?.lowercase()
      val android = ArtBridgePlatform.readSystemProperty("debug.hotswan.spreaderCache")?.lowercase()
      val explicit = jvm ?: android
      when (explicit) {
        "false", "0", "off", "no" -> false
        else -> true
      }
    }

    /**
     * False on Android API 32 and below. ART's `Transformers$Spreader` there mis-binds positional
     * arguments for ordinary descriptors that [isSpreaderUnsafe] cannot exclude without disabling the
     * spreader almost everywhere (for example a coroutine `launch$default` receiving the wrong object
     * as its `CoroutineScope`, ending in `IncompatibleClassChangeError`). The misbind throws an
     * `Error`, so [isMethodHandleAdapterFailure] cannot self-heal it. Android 13 reworked the
     * transformers; below it the spreader-free `invokeWithArguments` path is always used.
     */
    private val SPREADER_API_SAFE: Boolean = ArtBridgePlatform.spreaderApiSafe
  }

  /**
   * Cache key for INVOKESTATIC / INVOKEVIRTUAL / INVOKEINTERFACE handles, opcode-tagged so a virtual
   * and an interface lookup of the same descriptor do not collide. Non-`<init>` INVOKESPECIAL uses
   * [SpecialMhKey], since its handle depends on the receiver's class.
   */
  private data class MhKey(
    val opcode: Int,
    val owner: String,
    val name: String,
    val desc: String,
  )

  /**
   * Cache key for `findSpecial` handles. Includes the special caller: the handle performs
   * `invokespecial` as that class, so two subclasses making the same `super.foo()` need distinct
   * handles.
   */
  private data class SpecialMhKey(
    val owner: String,
    val name: String,
    val desc: String,
    val specialCaller: Class<*>,
  )

  private data class FieldKey(
    val owner: String,
    val name: String,
    val desc: String,
  )

  override fun invoke(
    opcode: Int,
    ownerInternalName: String,
    name: String,
    descriptor: String,
    receiver: Any?,
    args: Array<Any?>,
  ): Any? {
    if (opcode == INVOKESPECIAL && name == "<init>") {
      return invokeConstructor(ownerInternalName, descriptor, receiver, args)
    }
    // A non-constructor INVOKESPECIAL (`super.foo()` reaching an ART supertype) needs true
    // `invokespecial` semantics; a virtual handle would re-dispatch to the most-derived override and
    // recurse. `findSpecial` needs a private lookup of the calling class, so the handle is specific to
    // the receiver's class and cannot share the descriptor-keyed `mhCache`.
    if (opcode == INVOKESPECIAL) {
      val nonNullReceiver = receiver
        ?: throw NullPointerException("INVOKESPECIAL $ownerInternalName.$name$descriptor on null receiver")
      val mh = resolveSpecialMethodHandle(ownerInternalName, name, descriptor, nonNullReceiver.javaClass)
      // Value-class lowering may have erased the native parameter types to the underlying type while
      // the interpreter passes boxed value-class instances; see [coerceArgsForMethodHandle].
      val coercedArgs = coerceArgsForMethodHandle(mh, args, hasReceiver = true)
      val combined = arrayOfNulls<Any>(coercedArgs.size + 1)
      combined[0] = nonNullReceiver
      System.arraycopy(coercedArgs, 0, combined, 1, coercedArgs.size)
      return maybeBoxReturn(descriptor, mh.invokeWithArguments(*combined))
    }
    val key = MhKey(opcode, ownerInternalName, name, descriptor)
    val mh = mhCache.getOrPut(key) {
      resolveMethodHandle(opcode, ownerInternalName, name, descriptor)
    }
    // Value-class arg coercion, see [coerceArgsForMethodHandle].
    val coercedArgs = coerceArgsForMethodHandle(mh, args, hasReceiver = opcode != INVOKESTATIC)
    val invokeArgs = if (opcode == INVOKESTATIC) {
      coercedArgs
    } else {
      val combined = arrayOfNulls<Any>(coercedArgs.size + 1)
      combined[0] = receiver
      System.arraycopy(coercedArgs, 0, combined, 1, coercedArgs.size)
      combined
    }
    return maybeBoxReturn(descriptor, invokeWithSpreader(key, mh, invokeArgs))
  }

  /**
   * Unboxes each `@JvmInline value class` instance in [args] whose native parameter type is the
   * lowered underlying type. Returns [args] unchanged (no allocation) when nothing needs coercion.
   *
   * [hasReceiver] is true when the handle's first parameter is the receiver (virtual, interface and
   * non-constructor special calls), so the value-argument types start at index 1.
   */
  private fun coerceArgsForMethodHandle(
    mh: MethodHandle,
    args: Array<Any?>,
    hasReceiver: Boolean,
  ): Array<Any?> {
    val mhParams = mh.type().parameterArray()
    val skip = if (hasReceiver) 1 else 0
    val expected = mhParams.size - skip
    if (expected != args.size) return args // arity mismatch: let the call itself surface it.
    // Build a sliced view to feed ValueClassCoercion (which expects 1:1 with args).
    val paramTypes = if (skip == 0) mhParams else Array(expected) { mhParams[it + skip] }
    return ValueClassCoercion.unboxArgsForNative(args, paramTypes)
  }

  /**
   * Return-side value-class coercion. When the call-site [descriptor] returns `L<X>;` for a
   * `@JvmInline value class` `<X>` but the native [value] is the lowered underlying type, wraps it via
   * `<X>.box-impl(value)`. Returns [value] unchanged otherwise. A return type ART cannot load
   * (interpreter-only) is negative-cached so the hot path does not allocate a
   * `ClassNotFoundException` on every call.
   */
  private fun maybeBoxReturn(descriptor: String, value: Any?): Any? {
    if (value == null) return null
    val close = descriptor.indexOf(')')
    if (close < 0 || close + 1 >= descriptor.length) return value
    val retDesc = descriptor.substring(close + 1)
    if (!retDesc.startsWith("L") || !retDesc.endsWith(";")) return value
    val expectedCls = loadArtClassOrNull(retDesc.substring(1, retDesc.length - 1))
      ?: return value
    return ValueClassCoercion.boxReturnFor(value, expectedCls)
  }

  /**
   * [loadArtClass] with a negative cache: returns `null` for names ART cannot resolve (for example
   * interpreter-only types) without paying for a `ClassNotFoundException` on every later lookup.
   * [maybeBoxReturn] runs on every interpreter-to-ART return.
   */
  private val classNegativeCache = ConcurrentHashMap<String, Boolean>()
  private fun loadArtClassOrNull(internalName: String): Class<*>? {
    classCache[internalName]?.let { return it }
    if (classNegativeCache.containsKey(internalName)) return null
    return try {
      loadArtClass(internalName)
    } catch (_: ClassNotFoundException) {
      classNegativeCache[internalName] = true
      null
    } catch (_: NoClassDefFoundError) {
      classNegativeCache[internalName] = true
      null
    }
  }

  /**
   * Invokes [mh] through a cached spreader, falling back to plain `invokeWithArguments` (and
   * excluding the site) the first time the spreader adapter fails. An exception thrown by the callee
   * itself is rethrown as is and never retried, since a retry would repeat its side effects. An
   * adapter failure is a `WrongMethodTypeException`, `ClassCastException` or
   * `IllegalArgumentException` whose top frame is in the `java.lang.invoke` transformer machinery;
   * those conversions run before the target is entered.
   */
  private fun invokeWithSpreader(key: MhKey, mh: MethodHandle, invokeArgs: Array<Any?>): Any? {
    if (!SPREADER_ENABLED || !SPREADER_API_SAFE) return mh.invokeWithArguments(*invokeArgs)
    var spreader = spreaderCache[key]
    if (spreader === NO_SPREADER) return mh.invokeWithArguments(*invokeArgs)
    if (spreader == null) {
      val n = mh.type().parameterCount()
      // Exclude the known ART-quirk shapes (see [spreaderCache]): a varargs collector, an arity
      // mismatch, and any descriptor or resolved type that [isSpreaderUnsafe] or
      // [methodTypeIsSpreaderUnsafe] rejects.
      if (mh.isVarargsCollector || n != invokeArgs.size ||
        isSpreaderUnsafe(key.desc) || methodTypeIsSpreaderUnsafe(mh.type())
      ) {
        spreaderCache[key] = NO_SPREADER
        return mh.invokeWithArguments(*invokeArgs)
      }
      spreader = try {
        // `asSpreader` converts each element as if by `asType`, so primitives unbox themselves. An
        // explicit `asType(genericMethodType(n))` first would itself trigger the trailing-array quirk
        // on ART.
        mh.asSpreader(Array<Any?>::class.java, n)
      } catch (_: Throwable) {
        // ART cannot build a spreader for this adapter chain: use the plain path.
        spreaderCache[key] = NO_SPREADER
        return mh.invokeWithArguments(*invokeArgs)
      }
      spreaderCache[key] = spreader
    }
    return try {
      spreader.invoke(invokeArgs)
    } catch (t: Throwable) {
      if (isMethodHandleAdapterFailure(t)) {
        // The spread/asType machinery failed before the target was entered, so a retry is safe.
        spreaderCache[key] = NO_SPREADER
        mh.invokeWithArguments(*invokeArgs)
      } else {
        throw t // the callee's own exception: must not invoke twice.
      }
    }
  }

  private fun isMethodHandleAdapterFailure(t: Throwable): Boolean {
    if (t !is java.lang.invoke.WrongMethodTypeException &&
      t !is ClassCastException &&
      t !is IllegalArgumentException
    ) {
      return false
    }
    val top = t.stackTrace.firstOrNull() ?: return false
    val cn = top.className
    return cn.startsWith("java.lang.invoke.") ||
      cn.startsWith("jdk.internal.") ||
      cn.contains("\$Spreader") ||
      cn.contains("\$AsType") ||
      cn.contains("Transformers")
  }

  /**
   * Resolves a `findSpecial` [MethodHandle] for a non-`<init>` INVOKESPECIAL, the `super.foo()` case
   * where `foo` resolves to an ART supertype method. [receiverClass] is the receiver's runtime
   * class; the special caller is derived from it by [invokespecialCurrentClassFor]. Cached per
   * owner, name, descriptor and special caller.
   */
  private fun resolveSpecialMethodHandle(
    ownerInternalName: String,
    name: String,
    descriptor: String,
    receiverClass: Class<*>,
  ): MethodHandle {
    val refClass = loadArtClass(ownerInternalName)
    // Not `receiverClass`: see [invokespecialCurrentClassFor]. Deriving the JVMS current class here
    // also makes every receiver below the same `super`-calling class share one cached handle.
    val specialCaller = invokespecialCurrentClassFor(refClass, receiverClass)
    return resolveSpecialMethodHandle(ownerInternalName, name, descriptor, refClass, specialCaller)
  }

  /**
   * The class the JVM treats as the current class of a `super.<name>()` `invokespecial` whose
   * resolved owner is [refClass] and whose receiver is a [receiverClass] instance: the class on
   * [receiverClass]'s superclass chain whose direct superclass is [refClass]. Falls back to
   * [receiverClass] when there is none (an interface [refClass], or an unrelated receiver).
   *
   * `Lookup.findSpecial(refc, …, specialCaller)` re-applies JVMS 6.5 `invokespecial` selection
   * relative to `specialCaller`: it starts at `specialCaller.getSuperclass()` and binds the first
   * declaration it meets walking up to `refc`. With the receiver's runtime class as the caller, an
   * override between the two wins, and on a reloadable class that override is HotSwan's dispatch
   * stub, which issues the same `super` call again: a `StackOverflowError`. For `C : B : A` where
   * `B` overrides `foo` and `A.foo` is the target, caller `C` selects `B.foo` and caller `B` selects
   * `A.foo`. With only two levels both choices agree.
   *
   * Derived from the receiver's chain rather than the compiler-supplied lexical class on purpose:
   * `SiblingBodyRetargeter` rewrites a super call inside an anonymous object with the enclosing user
   * class's name, so the lexical name is not reliably the class holding the instruction.
   */
  private fun invokespecialCurrentClassFor(refClass: Class<*>, receiverClass: Class<*>): Class<*> {
    // No `refClass.isInterface` fast path is needed: an interface is never a `superclass`, so the
    // loop below already returns `receiverClass` for one.
    var c: Class<*>? = receiverClass
    while (c != null) {
      if (c.superclass == refClass) return c
      c = c.superclass
    }
    return receiverClass
  }

  private fun resolveSpecialMethodHandle(
    ownerInternalName: String,
    name: String,
    descriptor: String,
    refClass: Class<*>,
    specialCaller: Class<*>,
  ): MethodHandle = specialMhCache.getOrPut(SpecialMhKey(ownerInternalName, name, descriptor, specialCaller)) {
    val mt = MethodType.fromMethodDescriptorString(descriptor, classLoader)
    val privateLookup = privateAccessLookupIn(specialCaller)
      ?: throw IllegalAccessError(
        "INVOKESPECIAL $ownerInternalName.$name$descriptor (super-call into an ART supertype) " +
          "needs a private-access MethodHandles.Lookup on ${specialCaller.name}; neither " +
          "MethodHandles.privateLookupIn (API 33+ on Android; current device API $sdkInt) nor the " +
          "Lookup(Class,int) constructor was usable here. Keep this class off the interpreted " +
          "path with @HotPathArt.",
      )
    try {
      privateLookup.findSpecial(refClass, name, mt, specialCaller).fixedArity()
    } catch (e: NoSuchMethodException) {
      // `findSpecial` requires the method to be declared on `refClass` and does not walk supertypes
      // the way JVMS 5.4.3.3 resolution does. The super-call owner is the source-level superclass,
      // which may only inherit the target: `MainActivity.onResume()` names
      // `androidx.activity.ComponentActivity`, which inherits `onResume` from `android.app.Activity`,
      // and an interface default can be declared on a super-interface. Search superclasses and
      // super-interfaces breadth-first and retry on the declaring type.
      val seen = HashSet<Class<*>>()
      val queue = ArrayDeque<Class<*>>()
      refClass.superclass?.let(queue::add)
      refClass.interfaces.forEach(queue::add)
      while (queue.isNotEmpty()) {
        val c = queue.removeFirst()
        if (!seen.add(c)) continue
        try {
          // Re-derive the current class for this owner: the JVMS 6.5 restart point depends on the
          // owner being bound, and reusing the one computed for `refClass` would select the wrong
          // override again.
          val callerForC = invokespecialCurrentClassFor(c, specialCaller)
          val lookupForC = if (callerForC == specialCaller) privateLookup else privateAccessLookupIn(callerForC)
          if (lookupForC != null) {
            return lookupForC.findSpecial(c, name, mt, callerForC).fixedArity()
          }
        } catch (_: ReflectiveOperationException) {
          // Fall through to the enqueue below.
        }
        c.superclass?.let(queue::add)
        c.interfaces.forEach(queue::add)
      }
      throw NoSuchMethodError(
        "method $ownerInternalName.$name$descriptor not found (findSpecial; walked full superclass + interface hierarchy from ${refClass.name})",
      ).initCause(e) as Error
    } catch (e: IllegalAccessException) {
      // INVOKESPECIAL of a `private` method resolves against the method's own declaring class, not
      // the receiver. When a method declared on a superclass reads its own private member while
      // running on a subclass instance, the subclass has no private access and `findSpecial` with it
      // as the special caller throws. Retry with the declaring class: a private member is always
      // reachable from its own class, and the handle's receiver parameter widens to `refClass`, so
      // the subclass receiver still binds.
      if (refClass != specialCaller) {
        try {
          // `privateAccessLookupIn`, not `MethodHandles.privateLookupIn`: this retry must also work on
          // API 26 to 32, where only the trusted-Lookup route exists.
          val ownerLookup = privateAccessLookupIn(refClass)
          if (ownerLookup != null) {
            return@getOrPut ownerLookup.findSpecial(refClass, name, mt, refClass).fixedArity()
          }
        } catch (_: ReflectiveOperationException) {
          // Fall through to the original, more-informative error below.
        }
      }
      throw IllegalAccessError(
        "method $ownerInternalName.$name$descriptor not accessible via findSpecial from ${specialCaller.name}",
      ).initCause(e) as Error
    }
  }

  /**
   * A [MethodHandles.Lookup] with private access to [target], which `Lookup.findSpecial` requires,
   * or `null` when no route works so the caller can throw one informative error.
   *
   * Routes, in order:
   *  1. `MethodHandles.privateLookupIn`: Java 9+ and Android API 33+ (`sdkInt == 0` is a host JVM).
   *  2. The `Lookup(Class, int)` constructor, reflectively, with `allowedModes = -1` (TRUSTED), for
   *     Android API 26 to 32. `Lookup.checkSpecialCaller` only asks `hasPrivateAccess()`, which a
   *     trusted lookup satisfies, so `findSpecial` yields a genuine `invokespecial` handle. Retrofit
   *     uses the same route for Java 8 default methods below API 33.
   *
   * Never replace this with a virtual `MethodHandle` or `Method.invoke`: on a reloadable class the
   * most-derived override is HotSwan's own stub, so `super.foo()` would recurse forever. If both
   * routes fail the call throws; it never degrades to a virtual call.
   */
  private fun privateAccessLookupIn(target: Class<*>): MethodHandles.Lookup? =
    PrivateAccessLookup.privateAccessLookupIn(target, sdkInt, trustedLookupIn)

  /**
   * INVOKESPECIAL `<init>`: allocates and initializes a fresh instance via reflection.
   *
   * The caller must pass `receiver = null`. [StackInterpreter] pushes an [UninitializedToken] on NEW
   * and, after this returns, rebinds every token reference with [Frame.replaceAllRefs], because the
   * JDK cannot run a constructor on an existing instance.
   */
  private fun invokeConstructor(
    ownerInternalName: String,
    descriptor: String,
    receiver: Any?,
    args: Array<Any?>,
  ): Any? {
    check(receiver == null) {
      "ArtBridge.invoke for <init> must be called with receiver=null; " +
        "StackInterpreter rebinds the NEW sentinel via Frame.replaceAllRefs " +
        "(see UninitializedToken kdoc)"
    }
    val klass = loadArtClass(ownerInternalName)
    val ctor = findConstructorReflectively(klass, descriptor)
    // Value-class lowering may have changed a value-class constructor parameter to its underlying
    // type, while the interpreter pushed the boxed instance; unbox mismatched args.
    val coerced = ValueClassCoercion.unboxArgsForNative(args, ctor.parameterTypes)
    return ctor.newInstance(*coerced)
  }

  private fun findConstructorReflectively(klass: Class<*>, descriptor: String): Constructor<*> {
    val paramTypes = Descriptors.parseParameterDescriptors(descriptor).map { resolveTypeDescriptor(it) }.toTypedArray()
    return try {
      klass.getDeclaredConstructor(*paramTypes).also { it.isAccessible = true }
    } catch (e: NoSuchMethodException) {
      throw NoSuchMethodError("constructor ${klass.name}$descriptor not found").initCause(e) as Error
    }
  }

  private fun resolveMethodHandle(
    opcode: Int,
    ownerInternalName: String,
    name: String,
    descriptor: String,
  ): MethodHandle {
    val ownerClass = loadArtClass(ownerInternalName)
    val mt = MethodType.fromMethodDescriptorString(descriptor, classLoader)
    // `publicLookup().findStatic/findVirtual` only sees public methods declared on `ownerClass`. It
    // throws NoSuchMethodException for an inherited static (multifile facades such as
    // `IntrinsicsKt extends IntrinsicsKt__IntrinsicsKt`; `findStatic` does not walk the chain) and
    // IllegalAccessException for `@PublishedApi internal` or package-private methods. Both fall back
    // to a reflective walk over superclasses and interfaces.
    return try {
      val raw = when (opcode) {
        INVOKESTATIC -> lookup.findStatic(ownerClass, name, mt)
        INVOKEVIRTUAL, INVOKEINTERFACE -> lookup.findVirtual(ownerClass, name, mt)
        // INVOKESPECIAL is handled in `invoke()`: `<init>` by `invokeConstructor`, anything else by
        // `resolveSpecialMethodHandle`.
        INVOKESPECIAL -> error("ReflectionArtBridge: INVOKESPECIAL must not reach resolveMethodHandle")
        else -> error("ReflectionArtBridge.invoke: unsupported invoke opcode $opcode")
      }
      // ART quirk: when two overloads differ only in return type (Compose's
      // `RememberSaveableKt.rememberSaveable` returns `Object` in one and `MutableState` in the
      // other), `findStatic`/`findVirtual` may return either. Running the wrong body fails with a
      // ClassCastException, so fall back to the reflective path, which filters on return type.
      if (raw.type().returnType() != mt.returnType()) {
        resolveMethodHandleReflectively(opcode, ownerClass, name, descriptor)?.fixedArity()
          ?: raw.fixedArity()
      } else {
        raw.fixedArity()
      }
    } catch (e: ReflectiveOperationException) {
      (
        resolveMethodHandleReflectively(opcode, ownerClass, name, descriptor)
          ?: throw NoSuchMethodError("method $ownerInternalName.$name$descriptor not found").initCause(e) as Error
        )
        .fixedArity()
    }
  }

  /**
   * `Lookup.find*` and `unreflect` turn a vararg method into a varargs-collector handle, which would
   * wrap the trailing argument again. The interpreter always passes the exact descriptor arguments
   * (the bytecode already built the trailing array), so the collector behaviour is stripped.
   */
  private fun MethodHandle.fixedArity(): MethodHandle = if (isVarargsCollector) asFixedArity() else this

  /**
   * True when a spreader built for descriptor [desc] would hit a known ART spreader bug (see
   * [spreaderCache]): a trailing array parameter (`…[T;)R`) or a trailing bare `Object`
   * (`…Ljava/lang/Object;)R`). Reads the descriptor string rather than the resolved [MethodType],
   * because ART can generalize a generic-erased method's last parameter to `Object` after lookup and
   * lose the original `[T;`.
   */
  private fun isSpreaderUnsafe(desc: String): Boolean {
    val last = descriptorLastParam(desc)
    if (last.isEmpty()) return false
    return last.startsWith("[") || last == "Ljava/lang/Object;"
  }

  /**
   * Receiver-inclusive twin of [isSpreaderUnsafe]. The bytecode descriptor excludes the receiver, so
   * a virtual call on a receiver typed `java.lang.Object` (`Object.toString()`, an `Any?` receiver, a
   * generic-erased receiver) has a resolved handle of shape `(Object…)R`, and ART's spreader passes
   * the one-element `Object[]` as that receiver: `toString()` then runs on the args array. Applies
   * the same rule to the resolved handle's real parameter types. It can only divert a site to the
   * always-correct `invokeWithArguments` path.
   */
  private fun methodTypeIsSpreaderUnsafe(mt: java.lang.invoke.MethodType): Boolean {
    val last = mt.parameterArray().lastOrNull() ?: return false
    return last == Any::class.java || last.isArray
  }

  /**
   * The last parameter sub-descriptor of [desc] (for example `[Ljava/lang/Object;` or `I`), or `""`
   * when there are no parameters or the descriptor is malformed.
   */
  private fun descriptorLastParam(desc: String): String {
    val close = desc.indexOf(')')
    if (close <= 0) return ""
    var i = 1
    var lastStart = -1
    while (i < close) {
      lastStart = i
      when (desc[i]) {
        'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z' -> i++
        'L' -> {
          val semi = desc.indexOf(';', i)
          if (semi < 0) return ""
          i = semi + 1
        }
        '[' -> {
          while (i < close && desc[i] == '[') i++
          if (i >= close) return ""
          when (desc[i]) {
            'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z' -> i++
            'L' -> {
              val semi = desc.indexOf(';', i)
              if (semi < 0) return ""
              i = semi + 1
            }
            else -> return ""
          }
        }
        else -> return ""
      }
    }
    return if (lastStart >= 0) desc.substring(lastStart, i) else ""
  }

  /**
   * Fallback for [resolveMethodHandle] when `Lookup.find*` cannot see the method (inherited static or
   * non-public). Searches `ownerClass`, its superclasses and all super-interfaces for a declared
   * method matching name, parameter types and return type, then `setAccessible(true)` and
   * `lookup.unreflect(...)`. INVOKESTATIC accepts only static matches; the others only instance ones.
   */
  private fun resolveMethodHandleReflectively(
    opcode: Int,
    ownerClass: Class<*>,
    name: String,
    descriptor: String,
  ): MethodHandle? {
    val paramTypes = Descriptors.parseParameterDescriptors(descriptor).map { resolveTypeDescriptor(it) }.toTypedArray()
    // Filter on name, parameter types and return type: `getDeclaredMethod` ignores the return type and
    // would hit the same overload ambiguity as `resolveMethodHandle`.
    val returnType = resolveTypeDescriptor(descriptor.substring(descriptor.indexOf(')') + 1))
    val wantStatic = opcode == INVOKESTATIC
    val seen = HashSet<Class<*>>()
    val queue = ArrayDeque<Class<*>>().apply { add(ownerClass) }
    while (queue.isNotEmpty()) {
      val c = queue.removeFirst()
      if (!seen.add(c)) continue
      val m = c.declaredMethods.firstOrNull {
        it.name == name &&
          it.returnType == returnType &&
          it.parameterTypes.contentEquals(paramTypes)
      }
      if (m != null && java.lang.reflect.Modifier.isStatic(m.modifiers) == wantStatic) {
        m.isAccessible = true
        return lookup.unreflect(m)
      }
      c.superclass?.let { queue.add(it) }
      c.interfaces.forEach { queue.add(it) }
    }
    return null
  }

  override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? {
    val f = field(ownerInternalName, name, descriptor)
    return f.get(null)
  }

  override fun putStaticField(ownerInternalName: String, name: String, descriptor: String, value: Any?) {
    val f = field(ownerInternalName, name, descriptor)
    f.set(null, value)
  }

  override fun getInstanceField(ownerInternalName: String, receiver: Any, name: String, descriptor: String): Any? {
    val f = field(ownerInternalName, name, descriptor)
    return f.get(receiver)
  }

  override fun putInstanceField(ownerInternalName: String, receiver: Any, name: String, descriptor: String, value: Any?) {
    val f = field(ownerInternalName, name, descriptor)
    f.set(receiver, value)
  }

  private fun field(ownerInternalName: String, name: String, descriptor: String): Field {
    return fieldCache.getOrPut(FieldKey(ownerInternalName, name, descriptor)) {
      val klass = loadArtClass(ownerInternalName)
      // Walk the class hierarchy; getDeclaredField only sees the immediate class.
      var cursor: Class<*>? = klass
      while (cursor != null) {
        try {
          return@getOrPut cursor.getDeclaredField(name).also { it.isAccessible = true }
        } catch (_: NoSuchFieldException) {
          cursor = cursor.superclass
        }
      }
      // `HotSwanV2Server.handleReload` already rejects reloads that read unknown `R$*` fields, but a
      // class that was not reloaded (or a reflective read) can still reach a new resource here.
      // Name the real cause: Compose's live-edit boundary otherwise reports only an unrelated
      // downstream failure.
      val isRField = RFieldRefScanner.isRClassOwner(ownerInternalName)
      val msg = if (isRField) {
        "Resource field $ownerInternalName.$name not present on the install-time " +
          "DEX — APK reinstall required for new resources (strings/colors/drawables " +
          "added since last install have AAPT-assigned IDs that cannot be hot-pushed)."
      } else {
        "field $ownerInternalName.$name not found"
      }
      throw NoSuchFieldError(msg)
    }
  }

  override fun allocateInstance(ownerInternalName: String): Any {
    val klass = loadArtClass(ownerInternalName)
    return UnsafeAccess.unsafe.allocateInstance(klass)
  }

  override fun loadArtClass(internalName: String): Class<*> = classCache.getOrPut(internalName) {
    // Class.forName takes the dot form for plain names ("java.lang.String") and array descriptors
    // ("[Ljava.lang.String;"); the slash form throws ClassNotFoundException.
    val binaryName = internalName.replace('/', '.')
    // initialize = false: a CHECKCAST/INSTANCEOF probe must not run <clinit>.
    Class.forName(binaryName, false, classLoader)
  }

  /**
   * JVMS 5.5 initialization of the ART class, the `initialize = true` twin of [loadArtClass]. Not
   * routed through `classCache`: a cached `Class` is only resolved, not necessarily initialized.
   * `Class.forName(…, true, …)` is idempotent and cheap on an initialized class.
   */
  override fun initializeArtClass(internalName: String) {
    Class.forName(internalName.replace('/', '.'), true, classLoader)
  }

  /** Resolve a single field/parameter descriptor to a host `Class<?>`. */
  private fun resolveTypeDescriptor(desc: String): Class<*> = when (desc[0]) {
    'B' -> Byte::class.javaPrimitiveType!!
    'C' -> Char::class.javaPrimitiveType!!
    'D' -> Double::class.javaPrimitiveType!!
    'F' -> Float::class.javaPrimitiveType!!
    'I' -> Int::class.javaPrimitiveType!!
    'J' -> Long::class.javaPrimitiveType!!
    'S' -> Short::class.javaPrimitiveType!!
    'Z' -> Boolean::class.javaPrimitiveType!!
    // Only a return type can be `V` (JVMS bars it from parameters). `Void.TYPE` matches
    // `Method.getReturnType()` for a void method, so the return-type filter in
    // [resolveMethodHandleReflectively] works for void methods.
    'V' -> Void.TYPE
    'L' -> loadArtClass(desc.substring(1, desc.length - 1))
    '[' -> loadArtClass(desc) // arrays: Class.forName handles the bracketed name
    else -> error("bad descriptor '$desc'")
  }
}

/**
 * `sun.misc.Unsafe.allocateInstance` access through the `theUnsafe` static field, available on every
 * supported Android level (minSdk 26).
 */
internal object UnsafeAccess {
  val unsafe: sun.misc.Unsafe by lazy {
    val field = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
    field.isAccessible = true
    field.get(null) as sun.misc.Unsafe
  }
}
