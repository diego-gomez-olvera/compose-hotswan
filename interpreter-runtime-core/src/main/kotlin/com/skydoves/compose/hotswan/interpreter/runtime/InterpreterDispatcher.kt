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

import org.objectweb.asm.Opcodes.INVOKESTATIC

/**
 * Entry point into the interpreter: bundles a [ClassTable] and a [StackInterpreter] (with its
 * [ArtBridge]) so callers can register `.class` bytes and invoke methods by
 * `(internalName, name + desc, args)`.
 *
 * Hold a single instance per process. Reentrant: `interpret()` allocates a frame per call, and the
 * only shared mutable state is the class table, whose swaps are published through volatile
 * references.
 */
@InternalHotSwanApi
public class InterpreterDispatcher(
  public val classTable: ClassTable,
  private val artBridge: ArtBridge,
) {
  /** Internal so diagnostics in this module can reach the interpreter without a public hook. */
  internal val interpreter = StackInterpreter(classTable, artBridge)

  /**
   * Registers a class: installs it if the name is new, otherwise swaps it in while keeping its static
   * fields and `<clinit>` guard. Used for both startup registration and reloads.
   */
  public fun register(classBytes: ByteArray): InterpretedClass = classTable.installOrSwapFromBytecode(classBytes)

  /** Baseline registration: install if absent, never swap ([ClassTable.installIfAbsentFromBytecode]). */
  public fun registerBaseline(classBytes: ByteArray): InterpretedClass = classTable.installIfAbsentFromBytecode(classBytes)

  /**
   * Releases every recorded pre-reload `remember {}` slot value the interpreter holds.
   *
   * The recorder ([StackInterpreter.recordCacheValues]) lives for the session and its values can
   * capture an `Activity` (an interpreted lambda proxy closing over Compose callback captures), while
   * this dispatcher is reachable from the reload server for the whole process. The Android shell
   * calls this from `onActivityDestroyed` so the release happens at destroy rather than at the next
   * LRU eviction. Soft references are not used because soft reachability still reports the object as
   * retained in leak detectors.
   *
   * Exposed here because [StackInterpreter] is internal to the core. Safe to call at any time; see
   * [StackInterpreter.clearRecordedCacheValues].
   */
  public fun clearRecordedCacheValues() {
    interpreter.clearRecordedCacheValues()
  }

  /**
   * Invokes an interpreted method by `(internalName, name + desc)`.
   *
   * @param internalName JVM internal name of the owning class, for example
   *   `"com/skydoves/compose/hotswan/interpreter/fixtures/hello/GreetingKt"`.
   * @param nameAndDesc method name immediately followed by its JVM descriptor, for example
   *   `"GreetingFromInterpreter(Ljava/lang/String;Landroidx/compose/runtime/Composer;I)V"`. The
   *   trailing `I` is Compose's `$changed` mask; pass `0` for an initial composition.
   * @param args boxed arguments in declaration order, with `this` at `args[0]` for instance methods
   *   (Kotlin top-level composables are static methods on the `<File>Kt` class).
   * @throws IllegalStateException if the class is not registered or the method is not found.
   *
   * Guarded by [ReloadCrashBackstop]: a reload-attributable resolve failure (`NoSuchMethodError` and
   * kin, for example a member added by a reload resolved against a stale installed class) that
   * escapes inside the post-reload window is degraded to this call site's type default for one frame
   * and latches a clean `RestartRequired`. A loop guard rethrows if the same reload keeps failing.
   * Any other exception, or one outside the window, propagates unchanged.
   */
  public fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? {
    return try {
      dispatchInner(internalName, nameAndDesc, args)
    } catch (t: Throwable) {
      if (ReloadCrashBackstop.inPostReloadWindow() &&
        ReloadCrashBackstop.isReloadAttributable(t) &&
        ReloadCrashBackstop.onReloadAttributedFailure(internalName, nameAndDesc, t)
      ) {
        // Degrade this slot for this frame; the latched RestartRequired is surfaced on the next
        // reload. onReloadAttributedFailure has already logged it.
        defaultForReturnType(nameAndDesc)
      } else {
        // Not reload-attributable, outside the window, or the backstop asked to rethrow.
        throw t
      }
    }
  }

  private fun dispatchInner(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? {
    // A `super.foo(...)` call folded into the dispatch facade, keyed
    // `"super#<owner internalName>#<methodName><JVM desc>"`. args[0] is the receiver and args[1..]
    // the arguments. Routed to a true INVOKESPECIAL ([StackInterpreter.dispatchSuperCall]).
    if (nameAndDesc.startsWith(SUPER_KEY_PREFIX)) {
      val rest = nameAndDesc.substring(SUPER_KEY_PREFIX.length)
      val ownerEnd = rest.indexOf('#')
      require(ownerEnd >= 0) { "InterpreterDispatcher: malformed super# key '$nameAndDesc' (no owner separator)" }
      val ownerInternalName = rest.substring(0, ownerEnd)
      val nameDesc = rest.substring(ownerEnd + 1)
      val parenIdx = nameDesc.indexOf('(')
      require(parenIdx > 0) { "InterpreterDispatcher: malformed super# key '$nameAndDesc' (no method descriptor)" }
      val name = nameDesc.substring(0, parenIdx)
      val desc = nameDesc.substring(parenIdx)
      val receiver = args.firstOrNull()
      val callArgs = if (args.size <= 1) emptyArray() else args.copyOfRange(1, args.size)
      return interpreter.coerceForArtBoundary(
        interpreter.dispatchSuperCall(ownerInternalName, name, desc, receiver, callArgs),
      )
    }

    val cls = classTable.findInterpretedClass(internalName)
      ?: return missingClassFallback(internalName, nameAndDesc, args)
    val found = cls.findDeclaredMethod(nameAndDesc)
      ?: cls.findDeclaredMethod(normalizeSuspendFunctionType(nameAndDesc))
      ?: return missingMethodFallback(internalName, nameAndDesc, cls, args)
    val receiver = args.firstOrNull()
    // A shim coroutine's resume runs the body it started on, not necessarily the latest
    // (see coroutineBodyFor).
    val method = if (nameAndDesc == INVOKE_SUSPEND_NAME_DESC && receiver != null && receiver !is InterpreterInstance) {
      interpreter.coroutineBodyFor(receiver, cls, found)
    } else {
      found
    }
    val bound = ValueClassCoercion.bindStubArgs(nameAndDesc, method, args)
    // An interpreted method may return a Compose lambda it allocated (an InterpreterInstance);
    // present it to the ART caller as its FunctionN proxy.
    return interpreter.coerceForArtBoundary(interpreter.interpret(cls, method, bound))
  }

  /**
   * Whether [dispatch] can run a method of [internalName]: the class is registered, or a baseline this dispatcher
   * registers from on demand holds it. The same lookup [dispatch] makes, so the two cannot disagree, and O(1) with
   * no allocation on the steady path, since [Interpreter.dispatchReady] asks it on every rewritten call.
   *
   * False means [dispatch] would reach [missingClassFallback] and return a type default, which is never the method's
   * result; [Interpreter.dispatchReady] then runs the method's compiled body instead. That body is the module's own
   * code, so the call is correct but does not hot-reload, which the first miss of each class reports. [onArt] picks
   * the wording: on a device the missing baseline is a broken install; on a host JVM (a local unit test, a desktop
   * app) it is a baseline this classpath does not carry.
   */
  internal fun serves(internalName: String, onArt: Boolean): Boolean {
    if (classTable.findInterpretedClass(internalName) != null) return true
    // `contains` first: on the steady path it is a lock-free read, where `add` of a present key may lock a bin.
    if (!unservedClasses.contains(internalName) && unservedClasses.add(internalName)) {
      HotLog.w(
        TAG,
        "InterpreterDispatcher: class '$internalName' is in no interpreter baseline of ${baselineHome(onArt)}, so " +
          "its methods run as compiled and do not hot-reload. " + missingBaselineRemedy(onArt),
      )
    }
    return false
  }

  /** The classes [serves] has reported, so each is reported once rather than on every call. */
  private val unservedClasses: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  /**
   * Fallback for a dispatch whose owner class is not in the [ClassTable]. Rather than failing every
   * screen that touches the class, it first tries the DEX-resident `_INTERP` sibling
   * ([tryNativeInterpSibling]) and otherwise logs a warning and returns the type default for the
   * descriptor, so the call site paints nothing for this frame (for a hoisted Compose lambda the
   * return type is `Unit`, so the caller finishes normally).
   *
   * Only a stub with no compiled body to fall back to gets here: a rewritten method asks [Interpreter.dispatchReady]
   * first ([serves]), but a hoisted `ComposableSingletons$<File>Kt` lambda and a coroutine shim dispatch
   * unconditionally. A class can be missing when the build rewrote a body into a dispatch stub but did not package
   * the class's bytes, or when a module's baseline is not in this process.
   */
  private fun missingClassFallback(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? {
    // Generated and bootstrap code (Koin KSP, Dagger/Hilt, Circuit, androidx-startup) gets a dispatch
    // stub, but its `_INTERP` sibling is excluded from bytecode extraction. It is still loadable on
    // ART with the original body, and a type default for a non-null return would crash (for example
    // "null cannot be cast to non-null type KoinApplication" at startup).
    val native = tryNativeInterpSibling(internalName, nameAndDesc, args)
    if (native !== SIBLING_UNRESOLVED) return interpreter.coerceForArtBoundary(native)

    val onArt = ArtBridgePlatform.runsOnArt
    HotLog.w(
      TAG,
      "InterpreterDispatcher: class '$internalName' is in no interpreter baseline of ${baselineHome(onArt)}, so " +
        "'$nameAndDesc' did NOT run and returned a type default (a coroutine or a hoisted composable lambda has no " +
        "compiled body to fall back to). " + missingBaselineRemedy(onArt),
    )
    return defaultForReturnType(nameAndDesc)
  }

  /** Where the baseline of a running class would have to be: the installed app on a device, the classpath elsewhere. */
  private fun baselineHome(onArt: Boolean): String = if (onArt) "this app" else "this classpath"

  /** Why a class compiled by HotSwan has no baseline here, and what restores it. */
  private fun missingBaselineRemedy(onArt: Boolean): String = if (onArt) {
    "Its module was compiled by HotSwan but its baseline was not packaged into this APK (HotSwan 2.3.0 and older " +
      "skipped Android KMP libraries with Android resources off). Rebuild and reinstall the app with every module " +
      "on the same HotSwan version."
  } else {
    "Its module was compiled by HotSwan but no ${BaselineClassNaming.INDEX_RESOURCE_PATH} on this classpath lists " +
      "it (HotSwan 2.4.1 and older put a library's baseline on its own local unit tests only, not on those of the " +
      "modules that depend on it). Rebuild with every module on the same HotSwan version."
  }

  /**
   * Returned by [tryNativeInterpSibling] when no ART-loadable `_INTERP` sibling can serve the call.
   * A distinct object so a legitimate native `null` return is not mistaken for "not resolvable".
   */
  private val SIBLING_UNRESOLVED = Any()

  /**
   * Invokes the real method natively on the DEX-resident `_INTERP` sibling of an unregistered
   * dispatch class instead of returning a type default.
   *
   * The compiler replaces a method body with an `Interpreter.dispatch(...)` stub and emits a
   * `<Class>_INTERP` sibling carrying the original body. Bytecode extraction skips the sibling for
   * generated and bootstrap code (Koin KSP, Dagger/Hilt, Circuit, androidx-startup initializers),
   * but the compiled sibling is still in the DEX, so calling it natively runs the original code.
   *
   * Cannot recurse: only the original class's body is stubbed, never the `_INTERP` copy, so this is
   * one native hop. A call the sibling makes to another rewritten method goes through that method's
   * own stub, as usual.
   *
   * Limited to the file-facade static shape: the sibling hosts top-level functions as static methods
   * with the same `name + desc`, which is the shape of every DI or init entry point. Instance methods
   * on a class sibling take a `<Class>_INTERP` receiver that cannot be synthesized from the original
   * `this`, so they are not covered. A hoisted `ComposableSingletons$…Kt` lambda is an instance
   * `invoke` with no static twin, so it still gets the "paint nothing" fallback.
   *
   * @return the boxed native result (possibly `null`), or [SIBLING_UNRESOLVED] when no static
   *   `_INTERP` sibling method resolves on ART.
   */
  private fun tryNativeInterpSibling(
    internalName: String,
    nameAndDesc: String,
    args: Array<Any?>,
  ): Any? {
    // Already an `_INTERP` name: never re-suffix, and never take a second native hop.
    if (internalName.endsWith(INTERP_SUFFIX)) return SIBLING_UNRESOLVED

    val parenIdx = nameAndDesc.indexOf('(')
    if (parenIdx <= 0) return SIBLING_UNRESOLVED
    val name = nameAndDesc.substring(0, parenIdx)
    val desc = nameAndDesc.substring(parenIdx)
    // Constructors and `<clinit>` are never hosted as static facade siblings.
    if (name == "<init>" || name == "<clinit>") return SIBLING_UNRESOLVED

    // The compiled class keeps `$` in the facade's simple name, so the verbatim `+ _INTERP` is the real
    // binary name; the `$` to `_` variant is a defensive fallback.
    val verbatim = internalName + INTERP_SUFFIX
    val sanitizedSimple = run {
      val slash = internalName.lastIndexOf('/')
      val pkg = if (slash >= 0) internalName.substring(0, slash + 1) else ""
      val simple = internalName.substring(slash + 1).replace('$', '_')
      "$pkg$simple$INTERP_SUFFIX"
    }
    val candidates = if (verbatim == sanitizedSimple) listOf(verbatim) else listOf(verbatim, sanitizedSimple)

    for (sibling in candidates) {
      val loadable = runCatching { artBridge.loadArtClass(sibling) }.getOrNull() ?: continue
      // Only invoke when a matching public static method exists on the sibling, which rules out an
      // unrelated same-named class and keeps this to the static-facade shape.
      val hasStatic = loadable.declaredMethods.any { m ->
        m.name == name &&
          java.lang.reflect.Modifier.isStatic(m.modifiers) &&
          org.objectweb.asm.Type.getMethodDescriptor(m) == desc
      }
      if (!hasStatic) continue
      HotLog.i(
        TAG,
        "InterpreterDispatcher: class '$internalName' not registered but DEX-resident " +
          "sibling '$sibling' is — invoking '$nameAndDesc' natively (generated/bootstrap " +
          "code excluded from bytecode extraction; original body runs on ART).",
      )
      return artBridge.invoke(INVOKESTATIC, sibling, name, desc, null, args)
    }
    return SIBLING_UNRESOLVED
  }

  private fun missingMethodFallback(
    internalName: String,
    nameAndDesc: String,
    cls: InterpretedClass,
    args: Array<Any?>,
  ): Any? {
    // The class is registered but this method is missing from its sibling (for example a generated
    // overload the extractor skipped). Same remedy as a missing class.
    val native = tryNativeInterpSibling(internalName, nameAndDesc, args)
    if (native !== SIBLING_UNRESOLVED) return interpreter.coerceForArtBoundary(native)

    HotLog.w(
      TAG,
      "InterpreterDispatcher: method '$nameAndDesc' not found on '$internalName' " +
        "(declared methods: ${cls.methodTable.keys.take(6)}…) — returning default. " +
        "Composition slot for this call site will paint nothing this frame.",
    )
    return defaultForReturnType(nameAndDesc)
  }

  /**
   * The JVM default for the return type in [nameAndDesc], so a fallback leaves what the caller's
   * bytecode expects on the stack: `0`/`false` for primitives, `null` for references, and
   * `Unit.INSTANCE` for `Lkotlin/Unit;` so a composable caller's coerce-to-Unit does not fail.
   */
  private fun defaultForReturnType(nameAndDesc: String): Any? {
    val rparen = nameAndDesc.lastIndexOf(')')
    if (rparen < 0 || rparen + 1 >= nameAndDesc.length) return null
    val ret = nameAndDesc.substring(rparen + 1)
    return when (ret) {
      "V" -> null
      "Z" -> false
      "B" -> 0.toByte()
      "C" -> 0.toChar()
      "S" -> 0.toShort()
      "I" -> 0
      "J" -> 0L
      "F" -> 0f
      "D" -> 0.0
      "Lkotlin/Unit;" -> kotlin.Unit
      else -> null
    }
  }

  /**
   * Rewrites `kotlin/coroutines/SuspendFunctionN` to `kotlin/jvm/functions/Function<N+1>` in a lookup
   * key. The compiler's dispatch rewrite records the source-level parameter type
   * (`Lkotlin/coroutines/SuspendFunction1;` for a `suspend (T) -> Unit` parameter), but suspend
   * function types are lowered later, so the compiled method takes `Lkotlin/jvm/functions/Function2;`
   * (the continuation adds one to the function type's arity). Normalizing at lookup is simpler than
   * moving the rewrite after lowering.
   *
   * Returns the input unchanged when it contains no suspend function type, which is the common case.
   * Only runs after the exact lookup missed.
   */
  private fun normalizeSuspendFunctionType(nameAndDesc: String): String {
    if (!nameAndDesc.contains("Lkotlin/coroutines/SuspendFunction")) return nameAndDesc
    return SUSPEND_FUNCTION_TYPE_PATTERN.replace(nameAndDesc) { match ->
      val arity = match.groupValues[1].toInt()
      "Lkotlin/jvm/functions/Function${arity + 1};"
    }
  }

  internal companion object {
    /** Logcat tag shared with the server. */
    private const val TAG: String = "HotSwanV2"

    /**
     * Prefix of a `super.foo(...)` dispatch key, `"super#<owner internalName>#<methodName><JVM desc>"`.
     * Must match `DispatchBodyBuilder.buildSuperDispatchExpression`.
     */
    const val SUPER_KEY_PREFIX: String = "super#"

    /**
     * Suffix of the generated sibling class holding the original bodies. Must match
     * `ClassSplitter.INTERP_SUFFIX`.
     */
    const val INTERP_SUFFIX: String = "_INTERP"

    /** See [normalizeSuspendFunctionType]. */
    private val SUSPEND_FUNCTION_TYPE_PATTERN: Regex =
      Regex("""Lkotlin/coroutines/SuspendFunction(\d+);""")
  }
}
