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

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Builds `Function2` proxies that route every `invoke(...)` call into the interpreter, for the
 * ART-to-interpreter boundary (for example wrapping an interpreted composable as a
 * `Function2<Composer, Int, Unit>` for `composableLambda(...)`). General `FunctionN` synthesis for
 * INVOKEDYNAMIC sites lives in [InterpreterLambda].
 *
 * `java.lang.reflect.Proxy` rather than runtime code generation: `FunctionN` types are interfaces,
 * which is exactly what `Proxy` handles, with no DEX generation and no extra dependency.
 */
internal object ProxyFactory {

  /**
   * Creates a `Function2` proxy. Kotlin's `FunctionN` parameters are erased at runtime, so the proxy
   * is declared as `Function2<Any?, Any?, Any?>`.
   *
   * [dispatch] runs only for `invoke(...)`. The three `java.lang.Object` methods get identity-based
   * defaults so diagnostics, leak detectors and debuggers never re-enter the interpreter with
   * unexpected arguments.
   */
  @Suppress("UNCHECKED_CAST")
  fun createFunction2(
    classLoader: ClassLoader,
    dispatch: (Method, Array<out Any?>) -> Any?,
  ): Function2<Any?, Any?, Any?> = Proxy.newProxyInstance(
    classLoader,
    arrayOf(Function2::class.java),
    InvocationHandler { proxy, method, args ->
      if (method.declaringClass === Any::class.java) {
        when (method.name) {
          "toString" -> "InterpreterFunction2@${System.identityHashCode(proxy).toString(16)}"
          "hashCode" -> System.identityHashCode(proxy)
          "equals" -> proxy === args?.get(0)
          else -> throw AbstractMethodError("Unhandled Object method ${method.name}")
        }
      } else {
        dispatch(method, args ?: emptyArray())
      }
    },
  ) as Function2<Any?, Any?, Any?>
}
