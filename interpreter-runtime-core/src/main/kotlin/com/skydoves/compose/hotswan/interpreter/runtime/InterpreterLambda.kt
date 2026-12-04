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

import org.objectweb.asm.Handle
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Lambda synthesis for `LambdaMetafactory.metafactory` INVOKEDYNAMIC sites.
 *
 * ART has no `LambdaMetafactory` (D8 desugars lambdas at build time), but the interpreter runs the
 * undesugared `INVOKEDYNAMIC` bytecode and must produce the `kotlin.jvm.functions.FunctionN` (or
 * other SAM) instance the JDK would have.
 *
 * A [java.lang.reflect.Proxy] over the SAM interface answers the three kinds of call it receives:
 *  - the SAM method: the interpreted lambda body via [LambdaImplDispatcher], with the captures
 *    prepended to the invocation arguments;
 *  - an inherited `default` method (`Comparator.reversed`, `Function.andThen`, `Predicate.negate`,
 *    …): the interface's own body with the proxy as receiver, through [InterfaceDefaultInvoker],
 *    never the lambda body, whose argument count is the SAM's;
 *  - the three `Object` methods: identity-based answers, so debugger, leak-detector and logging code
 *    never re-enters the interpreter.
 *
 * Only `H_INVOKESTATIC` implementations are supported, which covers Kotlin and Java lambda
 * expressions (the compiler emits a synthetic static `lambda$<n>`). Instance-method and constructor
 * references fail with a named error.
 *
 * Not cached per call site: each visit carries different captures, and only the SAM interface and
 * implementation handle are call-site constants.
 */
internal object InterpreterLambda {

  private const val H_INVOKESTATIC = 6

  /**
   * Synthesizes a SAM-typed instance for a `LambdaMetafactory.metafactory` INVOKEDYNAMIC binding.
   *
   * @param samInterface the SAM interface (the return type of the call site's descriptor), resolved
   *   by the caller via [ArtBridge.loadArtClass].
   * @param implHandle the lambda body handle (`bsmArgs[1]`); must be `H_INVOKESTATIC`.
   * @param captures values popped off the operand stack per the call site's parameter descriptors.
   * @param classLoader proxy classloader; share it with the SAM interface so DEX linkage works on
   *   Android.
   * @param dispatcher routes the [implHandle] target to the interpreter or ART, with
   *   `args = captures ++ invocationArgs`.
   */
  fun synthesize(
    samInterface: Class<*>,
    implHandle: Handle,
    captures: Array<Any?>,
    classLoader: ClassLoader,
    dispatcher: LambdaImplDispatcher,
  ): Any {
    require(implHandle.tag == H_INVOKESTATIC) {
      ": only H_INVOKESTATIC lambda impls supported today; got tag=${implHandle.tag} " +
        "for ${implHandle.owner}.${implHandle.name}${implHandle.desc} — method references / " +
        "constructor references / instance-method bindings deferred to polish."
    }
    val implOwner = implHandle.owner
    val implNameAndDesc = implHandle.name + implHandle.desc
    val captureCount = captures.size
    val handler = InvocationHandler { proxy, method, args ->
      when {
        // `Object`'s three proxied methods, matched by signature rather than by
        // `declaringClass === Object`. Both HotSpot and Android register Object's methods first, so an
        // interface that re-declares one (`Comparator.equals`) still arrives as `Object.equals`; the
        // signature check simply does not depend on that ordering. It cannot swallow a SAM method:
        // JLS 9.8 excludes public `Object` methods from a functional interface's abstract method.
        isObjectMethod(method) -> when (method.name) {
          "toString" -> "InterpreterLambda<${samInterface.name}>@${System.identityHashCode(proxy).toString(16)}"
          "hashCode" -> System.identityHashCode(proxy)
          else -> proxy === args?.get(0)
        }

        // An inherited `default` method: the proxy intercepts it like the SAM method, but running the
        // lambda body for it would mismatch the argument count. Run the interface's own body instead.
        // `isDefault()` is reliable only because the runtime's minSdk is 26: below `--min-api 24`, D8
        // desugars a default into an abstract method plus a static `$default$` helper, and
        // `isDefault()` on the DEXed interface would be false. Lowering minSdk below 26 requires a
        // `$default$` fallback here.
        defaultMethodsEnabled && method.isDefault -> InterfaceDefaultInvoker.invoke(proxy, method, args)

        else -> {
          val invocationArgs = args ?: emptyArray()
          val totalArgs = arrayOfNulls<Any>(captureCount + invocationArgs.size)
          if (captureCount > 0) captures.copyInto(totalArgs, destinationOffset = 0)
          if (invocationArgs.isNotEmpty()) invocationArgs.copyInto(totalArgs, destinationOffset = captureCount)
          dispatcher.dispatch(implOwner, implNameAndDesc, totalArgs)
        }
      }
    }
    return Proxy.newProxyInstance(classLoader, arrayOf(samInterface), handler)
  }

  /**
   * The three `java.lang.Object` methods a [Proxy] forwards to its handler, matched by signature (see
   * the call site).
   */
  private fun isObjectMethod(method: Method): Boolean = when (method.name) {
    // `parameterTypes` clones its array on every call and this runs on every interpreted lambda
    // invocation, so it is read only in the one arm that needs an element.
    "hashCode", "toString" -> method.parameterCount == 0
    "equals" -> method.parameterCount == 1 && method.parameterTypes[0] === Any::class.java
    else -> false
  }

  /**
   * `adb shell setprop debug.hotswan.lambdaDefaults false`; see [defaultMethodsEnabled]. Kept within
   * 31 characters, the Android property-name limit before API 26, like every other `debug.hotswan.*`
   * knob.
   */
  internal const val DEFAULT_METHODS_SYSTEM_PROPERTY: String = "debug.hotswan.lambdaDefaults"

  /** `-Dhotswan.lambdaDefaults=false`; see [defaultMethodsEnabled]. */
  internal const val DEFAULT_METHODS_JVM_PROPERTY: String = "hotswan.lambdaDefaults"

  /**
   * Kill switch for the interface `default` method route, on by default. Off means every `default`
   * call on an interpreted lambda is dispatched into the lambda body with the wrong argument count.
   *
   * `adb shell setprop debug.hotswan.lambdaDefaults false` on a device (relaunch the app; Android
   * system properties are read once), `-Dhotswan.lambdaDefaults=false` elsewhere. The Android
   * property wins when set. Read once at class init; a `var` only so tests can flip it.
   */
  @Volatile
  internal var defaultMethodsEnabled: Boolean = readDefaultMethodsFlag()

  /** Test seam for [readDefaultMethodsFlag], whose parsing is what a user's `setprop` must hit. */
  internal fun readDefaultMethodsFlagForTest(): Boolean = readDefaultMethodsFlag()

  private fun readDefaultMethodsFlag(): Boolean {
    val raw = ArtBridgePlatform.readSystemProperty(DEFAULT_METHODS_SYSTEM_PROPERTY)
      ?.takeIf { it.isNotBlank() }
      ?: System.getProperty(DEFAULT_METHODS_JVM_PROPERTY, "true")
    return raw.lowercase() !in setOf("false", "0", "off", "no")
  }
}

/**
 * Routes an [InterpreterLambda] proxy's call to the interpreter (when `owner` is in the [ClassTable])
 * or to an ART target. Implemented inside [StackInterpreter].
 */
internal fun interface LambdaImplDispatcher {
  fun dispatch(owner: String, nameAndDesc: String, args: Array<Any?>): Any?
}
