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

import org.objectweb.asm.Type
import org.objectweb.asm.tree.MethodNode
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections

/**
 * Runtime carrier for an instance of an interpreter-resident class: what `NEW <interp-class>`
 * produces.
 *
 * Most user classes that get instantiated are real ART objects. The interpreter only allocates its
 * own instances for classes that exist in the runtime baseline but not in the APK's DEX, mostly
 * Compose composable-lambda classes (`<File>Kt$<fn>$<n>`), which `composableLambda(...)` creates via
 * `NEW; <init>(captures)` and which must look like a `kotlin.jvm.functions.FunctionN` to Compose.
 *
 *  - [ic]: the interpreted class.
 *  - [fields]: instance fields by name, filled by the `<init>` body's `putfield`s.
 *  - [toArtProxy]: a lazily built [java.lang.reflect.Proxy] over the interfaces the class
 *    implements, routing every interface call back into the interpreter. This is what ART code
 *    receives.
 *
 * A carrier whose class implements no resolvable interface cannot be a proxy, so it crosses to ART
 * as an [InterpreterOpaqueHolder], which [resolveInstance] unwraps the same way.
 */
internal class InterpreterInstance(@JvmField val ic: InterpretedClass) {

  /** Instance field slots, keyed by field name. Allows null values. */
  @JvmField val fields: MutableMap<String, Any?> = Collections.synchronizedMap(HashMap<String, Any?>())

  /** [InterpretedClass.finalFieldLayout] when this instance was built; a later swap may read fields it lacks. */
  @JvmField val builtFinalFields: Set<String> = ic.finalFieldLayout

  @Volatile private var artProxy: Any? = null

  /**
   * The [InterpreterContinuationBridge] / [InterpreterRestrictedContinuationBridge] this
   * suspend-continuation carrier presents to ART when the continuation bridge is active (default;
   * `-Dhotswan.continuationBridge=false` switches back to the proxy path).
   *
   * Built once and cached by [StackInterpreter.coerceForArtBoundary], which can coerce the carrier's
   * `completion` to a real ART `Continuation` (the bridge's super constructor reads
   * `completion.getContext()`). Separate from [artProxy] so the carrier can still hand out its
   * `FunctionN` proxy for other interface calls. Typed `Any?` to keep this file free of the
   * coroutine-internal supertypes.
   */
  @Volatile @JvmField
  var continuationBridge: Any? = null

  /**
   * The `invokeSuspend(Object)Object` body this carrier's coroutine started on, resolved on the first
   * resume and never re-resolved.
   *
   * A suspended coroutine's resume state (the `label` and the `L$0`/`I$0` spill slots in [fields]) is
   * meaningful only to the body that wrote it. A reload swaps method bodies in place on the same
   * [InterpretedClass], so without this pin the next resume would run the new body against the old
   * `label`, and kotlinc's guard (`IllegalStateException("call to 'resume' before 'invoke' with
   * coroutine")`) would fire on the coroutine's dispatcher and kill the process. This happens in
   * practice: inserting one `LaunchedEffect` renumbers every later index-named lambda class, so a
   * parked `collect {}` could resume into a different lambda's body.
   *
   * Pinned per instance and only for the resume entry point: an in-flight coroutine finishes on the
   * body it began on, while every carrier created after the swap (including the one [EffectRestarter]
   * gets by re-`create`-ing the prototype) runs the new body. The prototype is never
   * `invokeSuspend`-ed, so it is never pinned.
   */
  @Volatile @JvmField
  var pinnedInvokeSuspend: Pair<InterpretedClass, MethodNode>? = null

  /**
   * The [Proxy] this instance presents to ART code, built once on the first boundary crossing. Every
   * interface method (`invoke`, `invoke$default`, the erased `Function*.invoke` bridge,
   * `Continuation.resumeWith`, `KFunction.*`, …) goes to [dispatch], which re-enters the interpreter
   * with this instance as the receiver. `Object` methods get identity-based defaults so debugger,
   * leak-detector and logging code never re-enters the interpreter.
   *
   * @param ifaceClassesSupplier the transitive interface set (direct and inherited), so ART casts to
   *   `kotlin.reflect.KFunction` (via `FunctionReference`) or `kotlin.coroutines.Continuation` (via
   *   `BaseContinuationImpl`) hold.
   * @param dispatch `(instance, nameAndDesc, args) -> result`, supplied by [StackInterpreter].
   */
  fun toArtProxy(
    ifaceClassesSupplier: () -> List<Class<*>>,
    dispatch: (InterpreterInstance, String, Array<Any?>) -> Any?,
  ): Any {
    artProxy?.let { return it }
    synchronized(this) {
      artProxy?.let { return it }
      val ifaceClasses = ifaceClassesSupplier()
      if (ifaceClasses.isEmpty()) {
        // No resolvable interface, so a proxy is impossible. A new interpreter-only concrete type has
        // no ART class either, so native code can only store, retrieve, compare or print the value,
        // and hand it back to interpreted code (where [resolveInstance] unwraps it). Hand out one
        // identity-stable [InterpreterOpaqueHolder], cached like `artProxy`.
        val h = InterpreterOpaqueHolder(this)
        artProxy = h
        return h
      }
      val cl = ifaceClasses.first().classLoader ?: ClassLoader.getSystemClassLoader()
      // The handler is the proxy-to-carrier link ([ArtProxyHandler]), so an interpreted
      // `CHECKCAST <concrete>` on a proxy can unwrap to the carrier. Needed for
      // `remember { object : I { … } }`: kotlinc casts to the concrete anonymous class before the
      // final `CHECKCAST I`, and on recomposition `rememberedValue()` returns the stored proxy, which
      // cannot extend a class.
      val p = Proxy.newProxyInstance(cl, ifaceClasses.distinct().toTypedArray(), ArtProxyHandler(this, dispatch))
      artProxy = p
      return p
    }
  }

  override fun toString(): String = "InterpreterInstance<${ic.internalName}>"

  /**
   * The [InvocationHandler] behind every [toArtProxy] proxy, and the only proxy-to-carrier link.
   * `java.lang.Object` methods get identity-based defaults; every other method re-enters the
   * interpreter via [dispatch] with this carrier as the receiver. [resolveInstance] reads the carrier
   * back with [Proxy.getInvocationHandler].
   *
   * Do not replace this with a `WeakHashMap<Proxy, InterpreterInstance>`: the value (the carrier)
   * strongly references its key through [artProxy], so the key never becomes weakly reachable and
   * every carrier (with the captures in its [fields], possibly a destroyed `Activity`) would be pinned
   * for the life of the process. Held by the handler, the carrier lives exactly as long as its proxy.
   */
  private class ArtProxyHandler(
    @JvmField val instance: InterpreterInstance,
    private val dispatch: (InterpreterInstance, String, Array<Any?>) -> Any?,
  ) : InvocationHandler {
    override fun invoke(proxy: Any?, method: Method, args: Array<Any?>?): Any? =
      if (method.declaringClass === Any::class.java) {
        when (method.name) {
          "toString" ->
            "InterpreterInstance<${instance.ic.internalName}>@${Integer.toHexString(System.identityHashCode(proxy))}"
          "hashCode" -> System.identityHashCode(proxy)
          "equals" -> proxy === args?.getOrNull(0)
          else -> throw AbstractMethodError("Unhandled Object method ${method.name}")
        }
      } else {
        dispatch(instance, method.name + Type.getMethodDescriptor(method), args ?: emptyArray())
      }
  }

  internal companion object {
    /**
     * The [InterpreterInstance] that [ref] stands for when it is a value some carrier crossed the ART
     * boundary as, else null. Lets an interpreted `CHECKCAST <concrete>`, `INSTANCEOF` or `GETFIELD`
     * work on a proxy, which cannot be an instance of a concrete class itself. Every carrier kind is
     * unwrapped by a type check on the value; no side table is involved.
     */
    internal fun resolveInstance(ref: Any?): InterpreterInstance? {
      if (ref == null) return null
      if (ref is InterpreterInstance) return ref
      // A no-interface carrier crosses as an [InterpreterOpaqueHolder].
      if (ref is InterpreterOpaqueHolder) return ref.instance
      // A suspend-continuation carrier crosses as a real `ContinuationImpl` bridge; unwrap it when it
      // comes back into interpreted code.
      if (ref is InterpreterContinuationBridge) return ref.carrier
      if (ref is InterpreterRestrictedContinuationBridge) return ref.carrier
      if (!Proxy.isProxyClass(ref.javaClass)) return null
      // A proxy, but not necessarily ours: [InterpreterLambda], [ProxyFactory] and app code create
      // proxies with other handlers, and `as?` yields null for those.
      return (Proxy.getInvocationHandler(ref) as? ArtProxyHandler)?.instance
    }
  }
}

/**
 * ART-side stand-in for an [InterpreterInstance] whose class implements no resolvable interface, so
 * no [java.lang.reflect.Proxy] can be built for it.
 *
 * An ordinary ART object exposing no callable interface: a new interpreter-only type has no ART
 * class, so native code can only store, retrieve, compare and print it. When it comes back into
 * interpreted code, [InterpreterInstance.resolveInstance] unwraps it to [instance]. `equals` and
 * `hashCode` are identity-based, so a native `HashMap` probe never re-enters the interpreter.
 */
internal class InterpreterOpaqueHolder(@JvmField val instance: InterpreterInstance) {
  override fun equals(other: Any?): Boolean = this === other
  override fun hashCode(): Int = System.identityHashCode(this)
  override fun toString(): String = instance.ic.internalName
}
