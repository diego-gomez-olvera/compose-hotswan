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
package com.skydoves.compose.hotswan.reload

/**
 * Maps a funKey (the Compose restart-group key passed to `$composer.startRestartGroup(K)`,
 * identical to `@FunctionKeyMeta(key = K)`) to an override body. The compiler-injected prologue
 * calls [consult]; a reload transport calls [install].
 *
 * Compose-free so the injected prologue resolves it on every platform, including Kotlin/Native.
 * Each key's [Slot] is an identity-stable cell updated in place, so an adapter already handed out
 * keeps working after a re-install.
 */
object HotSwanRegistry {
    private val slots = HashMap<Int, Slot>()

    /** Installs or replaces the override body for [key], updating the existing [Slot] in place. */
    fun install(key: Int, body: Body) {
        val existing = slots[key]
        if (existing != null) existing.body = body else slots[key] = Slot(body)
    }

    /** The current override body for [key], or null (the prologue then runs the baseline body). */
    fun lookup(key: Int): Body? = slots[key]?.body

    /**
     * The single call the compiler-injected prologue emits. If an override for [key] is installed,
     * invokes it with [args] and returns `true`; otherwise returns `false` so the prologue falls
     * through to the baseline body.
     *
     * Folding lookup and invoke into one compiled call keeps the injected IR to one call and a
     * branch, with no `Function1.invoke` resolution in IR, which is fragile on the Kotlin/Native
     * backend.
     */
    fun consult(key: Int, args: Array<Any?>): Boolean {
        val body = slots[key]?.body ?: return false
        body.invoke(args)
        return true
    }

    /** Test hook: resets the process-global registry. */
    fun clear() = slots.clear()
}

/** An override body: receives the packed arguments, returns the (coerced) result. */
typealias Body = (Array<Any?>) -> Any?

/** Identity-stable per-key cell; [body] is swapped in place on re-install. */
class Slot(var body: Body)

/**
 * The HotSwan funKey for a `@Composable`: the registry and Compose-group key.
 *
 * Format: `"<fqName>(<receiverToken…>,<paramTypeFqn0>,<paramTypeFqn1>,…)".hashCode()`, where the
 * receiver tokens come from [hotswanExtensionReceiverToken] and [hotswanContextParameterToken] and
 * are absent without a receiver. Including the parameter types keeps overloads apart. The compiler
 * injectors ([RegistryPrologueInjector], [ReloadableAdapterInjector], [ComposableThunkInjector],
 * via `composableFunKey`) bake the identical string, and `String.hashCode()` is specified
 * identically on the JVM and Kotlin/Native, so a key computed here matches the baked one.
 */
fun hotswanFunKey(fqName: String, vararg paramTypeFqNames: String): Int =
    "$fqName(${paramTypeFqNames.joinToString(",")})".hashCode()

/**
 * The funKey token for an extension receiver.
 *
 * Receivers lead the signature in declaration order (context parameters, then the extension
 * receiver), so `fun A.Foo(s: String)` and a top-level `fun Foo(s: String)` get different keys:
 *
 * ```
 * hotswanFunKey("com.example.Foo", hotswanExtensionReceiverToken("com.example.A"), "kotlin.String")
 *   == "com.example.Foo(^ext:com.example.A,kotlin.String)".hashCode()
 * ```
 *
 * The `^` marker keeps these keys disjoint from the other ids minted over the same
 * `"<fq>(<comma list>)"` shape, none of which use `^`: registered-function ids, value-exit ids
 * `"<fq>(<receiverFq>)"` (which an unmarked zero-parameter extension key would equal), and the
 * `@`-suffixed and `#`-marked ids. A composable without a receiver has an empty token list, so its
 * key is unchanged.
 *
 * `FunKey.receiverKeyToken` in `:interpreter-compiler` and `OpStreamProducer.receiverKeyToken` in
 * `:interpreter-compiler-pre` derive the same token; all three must change together, or builds
 * would report reloads that never apply. The receiver is also the reload block's leading parameter
 * (`params[0]`), counted in its `valueParamCount`.
 */
fun hotswanExtensionReceiverToken(typeFqName: String): String = "$HOTSWAN_EXTENSION_RECEIVER_MARKER$typeFqName"

/** The funKey token for a context parameter; see [hotswanExtensionReceiverToken]. */
fun hotswanContextParameterToken(typeFqName: String): String = "$HOTSWAN_CONTEXT_PARAMETER_MARKER$typeFqName"

/** Marker for [hotswanExtensionReceiverToken], mirrored as `FunKey.RECEIVER_TOKEN_EXTENSION`. */
const val HOTSWAN_EXTENSION_RECEIVER_MARKER: String = "^ext:"

/** Marker for [hotswanContextParameterToken], mirrored as `FunKey.RECEIVER_TOKEN_CONTEXT`. */
const val HOTSWAN_CONTEXT_PARAMETER_MARKER: String = "^ctx:"
