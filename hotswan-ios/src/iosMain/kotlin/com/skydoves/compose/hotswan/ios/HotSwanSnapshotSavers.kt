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

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlin.reflect.KClass
import platform.Foundation.NSLog

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * [Saver] for a remembered [SnapshotStateList], injected by the `RememberSaveablePromoter` IR pass.
 *
 * Compose's `autoSaver` would persist the live list, which [HotSwanStateCodec] restores as a plain
 * `ArrayList`, failing the call site with a `ClassCastException`. This saver saves a plain `List`
 * (or `null`, resetting the slot, when it is not encodable) and restores a fresh snapshot list.
 *
 * [elementType] is a compile-time witness for the erased `T`: an edit such as
 * `mutableStateListOf<String>()` to `mutableStateListOf<Int>()` keeps the same slot key, so every
 * restored element must pass [KClass.isInstance] or the slot resets. A `null` element counts as a
 * mismatch. Only the element's own class is checked, not its type arguments.
 */
public fun <T> hotswanSnapshotStateListSaver(elementType: KClass<*>): Saver<SnapshotStateList<T>, Any> = Saver(
    save = { stateList ->
        // Non-encodable contents save null, which resets the slot.
        val plain = ArrayList<T>(stateList)
        if (HotSwanStateCodec.isEncodable(plain)) plain else null
    },
    restore = { saved ->
        // `as List<T>` is a real checked cast on the container, and a throw here would crash the
        // first frame after a swap; return `null` (reset) instead.
        try {
            // Check every element against the witness before planting any.
            val list = saved as List<*>
            val skewAt = list.indexOfFirst { !elementType.isInstance(it) }
            if (skewAt >= 0) {
                NSLog(
                    "$TAG snapshotStateListSaver: element #$skewAt is ${typeNameOf(list[skewAt])}, not " +
                        "${elementType.simpleName} -> reset (type skew across reloads)",
                )
                null
            } else {
                // A fresh, observable SnapshotStateList: the runtime type the call site expects.
                @Suppress("UNCHECKED_CAST")
                mutableStateListOf<T>().apply { addAll(list as List<T>) }
            }
        } catch (t: Throwable) {
            NSLog("$TAG snapshotStateListSaver: decode failed -> reset (${t.message})")
            null
        }
    },
)

/**
 * [SnapshotStateMap] counterpart of [hotswanSnapshotStateListSaver], with witnesses for both key
 * and value: a wrong-typed key would silently miss every lookup, and a wrong-typed value would
 * crash the first read.
 */
public fun <K, V> hotswanSnapshotStateMapSaver(
    keyType: KClass<*>,
    valueType: KClass<*>,
): Saver<SnapshotStateMap<K, V>, Any> = Saver(
    save = { stateMap ->
        val plain = LinkedHashMap<K, V>(stateMap)
        if (HotSwanStateCodec.isEncodable(plain)) plain else null
    },
    restore = { saved ->
        // Same guard as the list saver: `as Map<K, V>` is a checked `as Map<*, *>`.
        try {
            val map = saved as Map<*, *>
            val skew = map.entries.firstOrNull {
                !keyType.isInstance(it.key) || !valueType.isInstance(it.value)
            }
            if (skew != null) {
                NSLog(
                    "$TAG snapshotStateMapSaver: entry ${typeNameOf(skew.key)}=${typeNameOf(skew.value)} is not " +
                        "${keyType.simpleName}=${valueType.simpleName} -> reset (type skew across reloads)",
                )
                null
            } else {
                @Suppress("UNCHECKED_CAST")
                mutableStateMapOf<K, V>().apply { putAll(map as Map<K, V>) }
            }
        } catch (t: Throwable) {
            NSLog("$TAG snapshotStateMapSaver: decode failed -> reset (${t.message})")
            null
        }
    },
)

/** The runtime class name of a skewed payload element, for the reset diagnostic only. */
private fun typeNameOf(value: Any?): String = value?.let { it::class.simpleName ?: "?" } ?: "null"
