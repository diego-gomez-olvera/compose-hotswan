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

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import platform.Foundation.NSLog

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * Shared [Json] that ignores unknown keys, so an object that lost a field between reloads still
 * decodes. An added field needs a default value, or the value resets.
 */
private val hotswanJson: Json = Json { ignoreUnknownKeys = true }

/**
 * [Saver] for a `@Serializable` value, injected by the `RememberSaveablePromoter` IR pass as
 * `hotswanSerializableSaver(T.serializer())`. The value is saved as a JSON `String`; if encoding or
 * decoding throws, the value resets to its `init` instead of restoring partially.
 *
 * Requires `kotlin("plugin.serialization")` and `kotlinx-serialization-json` in the app.
 */
public fun <T> hotswanSerializableSaver(serializer: KSerializer<T>): Saver<T, Any> = Saver(
    save = { value ->
        try {
            hotswanJson.encodeToString(serializer, value)
        } catch (t: Throwable) {
            NSLog("$TAG serializableSaver: encode failed -> reset (${t.message})")
            null
        }
    },
    restore = { saved ->
        try {
            hotswanJson.decodeFromString(serializer, saved as String)
        } catch (t: Throwable) {
            NSLog("$TAG serializableSaver: decode failed -> reset (${t.message})")
            null
        }
    },
)

/**
 * `MutableState<@Serializable T>` counterpart of [hotswanSerializableSaver], restoring into a
 * fresh, observable `mutableStateOf`.
 */
public fun <T> hotswanSerializableStateSaver(serializer: KSerializer<T>): Saver<MutableState<T>, Any> = Saver(
    save = { state ->
        try {
            hotswanJson.encodeToString(serializer, state.value)
        } catch (t: Throwable) {
            NSLog("$TAG serializableStateSaver: encode failed -> reset (${t.message})")
            null
        }
    },
    restore = { saved ->
        try {
            mutableStateOf(hotswanJson.decodeFromString(serializer, saved as String))
        } catch (t: Throwable) {
            NSLog("$TAG serializableStateSaver: decode failed -> reset (${t.message})")
            null
        }
    },
)

/**
 * Saver for an explicit `rememberSaveable` over a `List<@Serializable T>`, such as a navigation
 * back stack. The promoter never injects it; use it in place of a hand-rolled `listSaver` whose
 * elements the codec cannot encode:
 *
 * ```
 * val stack = rememberSaveable(saver = hotswanSerializableListSaver(Route.serializer())) { … }
 * ```
 *
 * Most domain objects inside a user's own `Saver` are carried automatically by
 * [HotSwanDomainState]; this saver is the explicit alternative when you want a hand-controlled
 * schema.
 */
public fun <T> hotswanSerializableListSaver(elementSerializer: KSerializer<T>): Saver<List<T>, Any> {
    val listSerializer = ListSerializer(elementSerializer)
    return Saver(
        save = { list ->
            try {
                hotswanJson.encodeToString(listSerializer, list)
            } catch (t: Throwable) {
                NSLog("$TAG serializableListSaver: encode failed -> reset (${t.message})")
                null
            }
        },
        restore = { saved ->
            try {
                hotswanJson.decodeFromString(listSerializer, saved as String)
            } catch (t: Throwable) {
                NSLog("$TAG serializableListSaver: decode failed -> reset (${t.message})")
                null
            }
        },
    )
}
