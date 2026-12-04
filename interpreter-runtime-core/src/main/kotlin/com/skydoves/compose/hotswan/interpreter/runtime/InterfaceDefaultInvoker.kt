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

import java.lang.invoke.MethodHandle
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs an interface `default` method's own body on a [java.lang.reflect.Proxy] receiver without
 * re-entering that proxy's [java.lang.reflect.InvocationHandler].
 *
 * A proxy routes every interface method, abstract or default, through one handler. An
 * [InterpreterLambda] proxy is bound to a single `LambdaMetafactory` implementation method, so a call
 * to `Comparator.reversed()` or `Function.andThen(f)` must run the interface's default body with the
 * proxy as `this`, not the lambda body (whose argument count would not match).
 *
 * `method.invoke(proxy, …)` is a virtual dispatch that lands back on the proxy and recurses; a
 * default body needs `invokespecial` semantics. Two routes provide them, and both are needed:
 *  1. [java.lang.reflect.InvocationHandler.invokeDefault] (Java 16+), resolved reflectively because
 *     it does not exist on Android at any API level.
 *  2. `Lookup.unreflectSpecial(method, declaringInterface).bindTo(proxy)` through
 *     [PrivateAccessLookup] (`MethodHandles.privateLookupIn` on API 33+, the trusted
 *     `Lookup(Class, int)` constructor on API 26 to 32), the route Retrofit uses too. Every Android
 *     device takes this one.
 *
 * Route 2 fails on a modern host JVM for a `java.base` interface (HotSpot's `privateLookupIn` also
 * requires an open module, and JDK 14+ dropped the constructor), so the host JVM uses route 1 and
 * devices use route 2.
 *
 * Resolution is cached per [Method]; each call costs a map probe plus `bindTo`.
 */
internal object InterfaceDefaultInvoker {

  /**
   * `InvocationHandler.invokeDefault(Object, Method, Object[])`, or `null` where it does not exist
   * (every Android level). Resolved once.
   */
  private val INVOKE_DEFAULT: Method? by lazy {
    runCatching {
      java.lang.reflect.InvocationHandler::class.java.getMethod(
        "invokeDefault",
        Any::class.java,
        Method::class.java,
        Array<Any>::class.java,
      )
    }.getOrNull()
  }

  /** Route 2 handles, unbound (the receiver differs per proxy; the handle does not). */
  private val specialHandles = ConcurrentHashMap<Method, MethodHandle>()

  /**
   * Test seam: skip route 1 and take route 2, as every Android device does. A JDK test that leaves
   * this off verifies only the host route, which never ships to a device. A `var` only so tests can
   * flip and restore it.
   */
  @Volatile
  internal var forceSpecialLookupRoute: Boolean = false

  /**
   * Invokes [method]'s default body with [proxy] as the receiver. The caller must already have
   * checked `method.isDefault`.
   *
   * Rethrows whatever the body throws, unwrapped (never an [InvocationTargetException]), so the app
   * sees the same exception a native call would raise.
   */
  fun invoke(proxy: Any, method: Method, args: Array<Any?>?): Any? {
    val callArgs = args ?: EMPTY_ARGS
    INVOKE_DEFAULT?.takeIf { !forceSpecialLookupRoute }?.let { invokeDefault ->
      try {
        return invokeDefault.invoke(null, proxy, method, callArgs)
      } catch (e: InvocationTargetException) {
        // The default body's own exception: rethrow it unwrapped. Falling through to route 2 would
        // run the body a second time.
        throw e.cause ?: e
      } catch (_: ReflectiveOperationException) {
        // Route 1 refused the call (`invokeDefault` is caller-sensitive and can reject a method or
        // proxy). Fall through: on Compose Desktop route 2 can still succeed for an app interface.
      } catch (_: IllegalArgumentException) {
        // Same: thrown for "not a default method of a proxy interface".
      }
    }
    val handle = specialHandles[method] ?: resolveSpecialHandle(method).also { specialHandles[method] = it }
    return handle.bindTo(proxy).invokeWithArguments(*callArgs)
  }

  private fun resolveSpecialHandle(method: Method): MethodHandle {
    val iface = method.declaringClass
    val lookup = PrivateAccessLookup.privateAccessLookupIn(iface)
      ?: throw unsupported(method, "no private-access MethodHandles.Lookup could be built on ${iface.name}")
    return try {
      // `.fixedArity()`, as for every handle handed to ART (see `ReflectionArtBridge`): on a vararg
      // default method `unreflectSpecial` returns a varargs collector, and ART can re-wrap the
      // trailing array of a reshaped collector handle without any exception.
      lookup.unreflectSpecial(method, iface).fixedArity()
    } catch (e: IllegalAccessException) {
      throw unsupported(method, "Lookup.unreflectSpecial refused it: ${e.message}").initCause(e)
        as UnsupportedOperationException
    }
  }

  /**
   * The named failure. Unreachable on supported devices (route 2 covers API 26+) and on JDK 16+ hosts
   * (route 1); a diagnostic for an unforeseen runtime.
   */
  private fun unsupported(method: Method, why: String): UnsupportedOperationException =
    UnsupportedOperationException(
      "HotSwan cannot run the default method ${method.declaringClass.name}.${method.name} on an " +
        "interpreted lambda on this runtime: $why. Neither InvocationHandler.invokeDefault " +
        "(Java 16+; absent from ART) nor Lookup.unreflectSpecial was usable. Keep the class that " +
        "creates this lambda off the interpreted path with @HotPathArt, or disable the interpreted-lambda default-" +
        "method path with `-D${InterpreterLambda.DEFAULT_METHODS_JVM_PROPERTY}=false` " +
        "(`adb shell setprop ${InterpreterLambda.DEFAULT_METHODS_SYSTEM_PROPERTY} false`, then " +
        "relaunch) — but note that with that switch off this same call fails with an " +
        "ArrayIndexOutOfBoundsException, so it is a diagnostic switch and not " +
        "a remedy. Please report this message.",
    )

  /** Same as `ReflectionArtBridge.fixedArity()`, kept local because it is a single guarded call. */
  private fun MethodHandle.fixedArity(): MethodHandle = if (isVarargsCollector) asFixedArity() else this

  /**
   * Test probe: whether route 2 was taken for [method]. Route 1 caches nothing, so `true` proves the
   * `unreflectSpecial` path ran.
   */
  internal fun hasSpecialHandleFor(method: Method): Boolean = specialHandles.containsKey(method)

  /**
   * Test seam: drops every cached route 2 handle. The cache is process-global and `Method.equals`
   * compares declaring class, name and parameters, so a handle cached by an earlier test would make
   * [hasSpecialHandleFor] true for the wrong reason.
   */
  internal fun clearSpecialHandles() = specialHandles.clear()

  private val EMPTY_ARGS = arrayOfNulls<Any>(0)
}
