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

import java.lang.invoke.MethodHandles

/**
 * Builds a private-access [MethodHandles.Lookup] on an arbitrary class.
 *
 * Both consumers need a true JVMS `invokespecial`, which `Lookup.findSpecial` /
 * `Lookup.unreflectSpecial` only grant to a lookup with private access to the current class:
 *  - [ReflectionArtBridge]: `super.foo()` from interpreted code into an ART supertype. A virtual
 *    handle would re-dispatch to the most-derived override, HotSwan's own stub, and recurse.
 *  - [InterfaceDefaultInvoker]: an interface `default` method on an [InterpreterLambda] proxy. A
 *    virtual handle would re-enter the proxy's own handler and recurse.
 *
 * Routes, in order:
 *  1. [MethodHandles.privateLookupIn]: Java 9+ and Android API 33+ (`sdkInt == 0` is a host JVM; see
 *     [ArtBridgePlatform.sdkInt]).
 *  2. The `Lookup(Class, int)` constructor, reflectively, with `allowedModes = -1` (TRUSTED), for
 *     Android API 26 to 32. `Lookup.checkSpecialCaller` only asks `hasPrivateAccess()`, which a
 *     trusted lookup satisfies for any class. Retrofit uses the same route for Java 8 default methods.
 *
 * On HotSpot, route 1 also requires the target's module to be open to the caller, so it fails for a
 * `java.base` interface such as `java.util.Comparator`; ART has no modules. A caller that can be
 * handed a JDK interface needs its own fallback (see [InterfaceDefaultInvoker]'s
 * `InvocationHandler.invokeDefault` route).
 *
 * Returns `null` when no route works, so the caller can throw one informative error. Never degrade
 * to a virtual handle instead.
 */
internal object PrivateAccessLookup {

  /**
   * `MethodHandles.Lookup.TRUSTED`, the `allowedModes` value both the JDK and ART use for "every
   * access check is satisfied"; `Lookup.checkSpecialCaller` returns immediately for it.
   */
  private const val TRUSTED_LOOKUP_MODES: Int = -1

  /**
   * `MethodHandles.Lookup(Class, int)`, reflectively: the only way to build a private-access `Lookup`
   * on Android API 26 to 32. `null` when the constructor is unreachable (a JDK without it, or an ART
   * hidden-API block); the caller then throws the same named error as without this route.
   *
   * Lazy on purpose: ART logs a `hiddenapi: Accessing hidden method …` line on resolution, and
   * resolving eagerly would put that line in the log of every app, including API 33+ devices that
   * never take this route.
   */
  private val TRUSTED_LOOKUP_CTOR: java.lang.reflect.Constructor<MethodHandles.Lookup>? by lazy {
    runCatching {
      MethodHandles.Lookup::class.java
        .getDeclaredConstructor(Class::class.java, Int::class.javaPrimitiveType)
        .apply { isAccessible = true }
    }.getOrNull()
  }

  /**
   * Route 2 alone. On API 26 to 32 ART reports the constructor as greylisted
   * (`unsupported, reflection, allowed`), not blocked. Returns `null` on JDK 14+, which replaced it
   * with a three-argument form.
   */
  fun trustedLookupIn(target: Class<*>): MethodHandles.Lookup? {
    val ctor = TRUSTED_LOOKUP_CTOR ?: return null
    return runCatching { ctor.newInstance(target, TRUSTED_LOOKUP_MODES) }.getOrNull()
  }

  /**
   * Both routes, in order. [sdkInt] and [trustedLookup] are parameters only so a JVM test can pin an
   * Android level and supply a working route 2, which the host JDK cannot exercise.
   */
  fun privateAccessLookupIn(
    target: Class<*>,
    sdkInt: Int = ArtBridgePlatform.sdkInt,
    trustedLookup: (Class<*>) -> MethodHandles.Lookup? = ::trustedLookupIn,
  ): MethodHandles.Lookup? {
    // Route 1, the supported API. `sdkInt == 0` means a host JVM, which always has it.
    if (sdkInt == 0 || sdkInt >= ArtBridgePlatform.TIRAMISU_SDK) {
      runCatching { MethodHandles.privateLookupIn(target, MethodHandles.lookup()) }
        .getOrNull()?.let { return it }
    }
    // Route 2: API 26 to 32, and a fallback if route 1 threw on a newer level.
    return trustedLookup(target)
  }
}
