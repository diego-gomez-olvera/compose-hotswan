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
package com.skydoves.compose.hotswan.ios

import kotlin.reflect.KClass
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializerOrNull
import platform.Foundation.NSLog

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * Shared [Json] for the rung-1 codec, with the same `ignoreUnknownKeys` policy as
 * [hotswanSerializableSaver] so a removed field still decodes.
 */
private val domainJson: Json = Json { ignoreUnknownKeys = true }

/**
 * Teaches this image how to rebuild a `@Serializable` domain type on restore. Kotlin/Native cannot
 * look up a class by name, so the decode side needs this; the encode side does not.
 *
 * Call it before the first `HotSwanReloadableRoot` composition (a `LaunchedEffect` is too late),
 * typically from the app's entry point:
 *
 * ```
 * fun MainViewController(): UIViewController {
 *     hotSwanRegisterDomainType(AppRoute.serializer())
 *     return ComposeUIViewController { HotSwanReloadableRoot { App() } }
 * }
 * ```
 *
 * Idempotent. A different serializer claiming an already registered `@SerialName` is reported and
 * ignored. Call from the main thread. ObjC-exported types need no registration (rung 2).
 */
fun <T : Any> hotSwanRegisterDomainType(serializer: KSerializer<T>) {
    HotSwanDomainCodecs.registerSerializable(serializer)
}

/**
 * Two-sided form of [hotSwanRegisterDomainType]: also pass [kClass] when the save side cannot
 * discover the serializer itself (a hand-written `KSerializer` for a non-`@Serializable` type, or a
 * generic type). Clears any earlier refusal for [kClass].
 */
fun <T : Any> hotSwanRegisterDomainType(kClass: KClass<T>, serializer: KSerializer<T>) {
    HotSwanDomainCodecs.registerSerializable(serializer, kClass)
}

/**
 * How one domain type is reduced to, and rebuilt from, a plain `String`.
 *
 * @property typeId the identity written into the sentinel: the `serialName` for [RUNG_SERIALIZER],
 *   the ObjC-export stem for [RUNG_OBJC].
 * @property rung which ladder rung produced this codec, so the new image knows how to invert it.
 */
internal class HotSwanDomainCodec(
    val typeId: String,
    val rung: Char,
    val encode: (Any) -> String,
    val decode: (String) -> Any?,
    /**
     * What produced this codec, compared by identity to tell a duplicate registration from a
     * genuine `@SerialName` collision.
     */
    val source: Any,
)

/** Rung 1: exact, needs no ObjC export, needs `@Serializable`. */
internal const val RUNG_SERIALIZER: Char = 'S'

/** Rung 2: widest reach, needs no codegen, needs the type to be ObjC-exported. */
internal const val RUNG_OBJC: Char = 'O'

/**
 * The domain-type ladder: how an app-defined object crosses a Kotlin/Native warm restart, cheapest
 * rung first.
 *
 *  1. [RUNG_SERIALIZER]: `value::class.serializerOrNull()`, which works on Kotlin/Native through a
 *     compiler-built table. Exact, but the decode side needs [registerSerializable].
 *  2. [RUNG_OBJC]: the ObjC export surface ([HotSwanObjCDomainCodec]). Needs no `@Serializable` or
 *     registration, only an exported class.
 *
 * A value no rung can carry is left for [HotSwanStateCodec] to drop with an attributed reason.
 */
internal object HotSwanDomainCodecs {

    /** Discovered-or-registered codecs, keyed by the live runtime class (encode side). */
    private val byClass = LinkedHashMap<KClass<*>, HotSwanDomainCodec>()

    /** The same codecs keyed by rung and wire id (decode side); the two rungs' id spaces differ. */
    private val byId = LinkedHashMap<String, HotSwanDomainCodec>()

    /** Classes known to be un-lowerable, with the reason, so each type is probed only once. */
    // Keyed by `KClass`, not name: `qualifiedName` is null for local and anonymous classes.
    private val refusals = LinkedHashMap<KClass<*>, String>()

    private fun key(rung: Char, typeId: String): String = "$rung|$typeId"

    /**
     * Registers [serializer]'s type for rung-1 decoding; see [hotSwanRegisterDomainType]. On a
     * `@SerialName` collision the first registration wins, so state never restores as the wrong
     * type.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> registerSerializable(serializer: KSerializer<T>, kClass: KClass<T>? = null) {
        val codec = serializableCodec(serializer as KSerializer<Any>)
        // A KClass also teaches the save side and clears any earlier refusal.
        if (kClass != null) {
            byClass[kClass] = codec
            refusals.remove(kClass)
        }
        val existing = byId[key(RUNG_SERIALIZER, codec.typeId)]
        if (existing != null) {
            if (existing.source !== serializer) {
                NSLog(
                    "$TAG domain: @SerialName collision — '${codec.typeId}' is claimed by two different " +
                        "serializers; keeping the first. Give one of the types a distinct @SerialName, or " +
                        "its state will restore as the other type.",
                )
            }
            return
        }
        byId[key(RUNG_SERIALIZER, codec.typeId)] = codec
    }

    /** Builds a rung-1 codec from an already-erased serializer. */
    fun serializableCodec(serializer: KSerializer<Any>): HotSwanDomainCodec = HotSwanDomainCodec(
        typeId = serializer.descriptor.serialName,
        rung = RUNG_SERIALIZER,
        encode = { domainJson.encodeToString(serializer, it) },
        decode = { domainJson.decodeFromString(serializer, it) },
        source = serializer,
    )

    /**
     * The encode side: the first rung that can reduce [value] to a `String`, or `null`. Results,
     * including refusals, are cached per class.
     */
    @OptIn(InternalSerializationApi::class)
    fun forValue(value: Any, note: Boolean = true): HotSwanDomainCodec? {
        byClass[value::class]?.let { return it }
        if (refusals.containsKey(value::class)) return null

        // `serializerOrNull()` throws for a generic type instead of returning null.
        @Suppress("UNCHECKED_CAST")
        val ser = runCatching { (value::class as KClass<Any>).serializerOrNull() }
        val rung1 = ser.getOrNull()
        var collided = false
        if (rung1 != null) {
            val codec = serializableCodec(rung1)
            // First claim on a serialName wins, as in registerSerializable.
            val existing = byId[key(RUNG_SERIALIZER, codec.typeId)]
            if (existing == null || existing.source === rung1) {
                byClass[value::class] = codec
                byId[key(RUNG_SERIALIZER, codec.typeId)] = codec
                return codec
            }
            collided = true
        }

        // Rung 2.
        val rung2 = HotSwanObjCDomainCodec.codecFor(value)
        if (rung2 != null) {
            byClass[value::class] = rung2
            byId[key(RUNG_OBJC, rung2.typeId)] = rung2
            return rung2
        }

        if (!note) return null
        noteRefusal(
            value,
            buildString {
                append("no rung applied — ")
                append(
                    when {
                        collided -> "rung1: its @SerialName is already claimed by another type"
                        ser.isFailure -> "rung1: serializerOrNull() threw (a GENERIC @Serializable type " +
                            "cannot be resolved from a runtime class)"
                        else -> "rung1: not @Serializable"
                    },
                )
                append("; rung2: ")
                append(HotSwanObjCDomainCodec.refusalReason(value))
            },
        )
        return null
    }

    /** The decode side: the codec for a sentinel of [rung] and [typeId], or `null`. */
    fun forId(rung: Char, typeId: String): HotSwanDomainCodec? {
        byId[key(rung, typeId)]?.let { return it }
        // Rung 2 needs no registration: the ObjC runtime is the name-to-class lookup.
        if (rung == RUNG_OBJC) {
            val codec = HotSwanObjCDomainCodec.codecForStem(typeId)
            if (codec != null) {
                byId[key(RUNG_OBJC, typeId)] = codec
                return codec
            }
        }
        return null
    }

    /** Records, once per distinct type, that no rung could carry [value]. */
    private fun noteRefusal(value: Any, reason: String) {
        if (refusals.put(value::class, reason) == null) {
            NSLog(
                "$TAG domain: cannot carry '${typeNameOf(value)}' across a reload: $reason (reported once)",
            )
        }
    }

    private fun typeNameOf(value: Any): String =
        value::class.qualifiedName ?: value::class.simpleName ?: "<anonymous>"

    /** One line naming every domain type this image gave up on and why, or `null`. */
    fun refusalSummary(): String? {
        if (refusals.isEmpty()) return null
        val head = refusals.entries.take(6)
            .joinToString("; ") { "${it.key.qualifiedName ?: it.key.simpleName ?: "<anonymous>"}: ${it.value}" }
        val more = refusals.size - 6
        return if (more > 0) "$head (+$more more type(s))" else head
    }

    /** How many distinct types were refused (poll this, never the summary string). */
    fun refusalKindCount(): Int = refusals.size

    /** Test seam: a freshly loaded image starts with an empty table. */
    fun reset() {
        byClass.clear()
        byId.clear()
        refusals.clear()
    }

    /** Test/diagnostic seam: the wire ids this image can currently invert. */
    fun registeredIds(): Set<String> = byId.keys.toSet()
}
