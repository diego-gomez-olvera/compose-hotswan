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
import platform.Foundation.NSLog

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * [Saver] for a plain `enum` value, injected by the `RememberSaveablePromoter` IR pass as
 * `hotswanEnumSaver(E.values())`.
 *
 * An enum is not a [HotSwanStateCodec] leaf, so this saves the constant's `name` and restores it by
 * name; [values] comes from the compiler, so no reflection is needed. An unknown name (a renamed or
 * removed constant) or a throw restores `null`, and `rememberSaveable` falls back to `init`.
 */
public fun <E : Enum<E>> hotswanEnumSaver(values: Array<E>): Saver<E, Any> = Saver(
    save = { value ->
        try {
            value.name
        } catch (t: Throwable) {
            NSLog("$TAG enumSaver: encode failed -> reset (${t.message})")
            null
        }
    },
    restore = { saved ->
        try {
            val name = saved as String
            // An unknown name yields null: a graceful reset.
            values.firstOrNull { it.name == name }
        } catch (t: Throwable) {
            NSLog("$TAG enumSaver: decode failed -> reset (${t.message})")
            null
        }
    },
)

/** `MutableState<E>` counterpart of [hotswanEnumSaver], restoring into a fresh `mutableStateOf`. */
public fun <E : Enum<E>> hotswanEnumStateSaver(values: Array<E>): Saver<MutableState<E>, Any> = Saver(
    save = { state ->
        try {
            state.value.name
        } catch (t: Throwable) {
            NSLog("$TAG enumStateSaver: encode failed -> reset (${t.message})")
            null
        }
    },
    restore = { saved ->
        try {
            val name = saved as String
            // Null (not a null-valued state) so rememberSaveable falls back to init.
            values.firstOrNull { it.name == name }?.let { mutableStateOf(it) }
        } catch (t: Throwable) {
            NSLog("$TAG enumStateSaver: decode failed -> reset (${t.message})")
            null
        }
    },
)

/**
 * [Saver] for a `Set` of enum constants, saved as a `List<String>` of names and restored as an
 * insertion-ordered set. Unknown names are dropped, so a partially renamed enum restores the still
 * valid subset; a throw resets the slot.
 */
public fun <E : Enum<E>> hotswanEnumSetSaver(values: Array<E>): Saver<Set<E>, Any> = Saver(
    save = { set ->
        try {
            // A List<String> of names (T_LIST of T_STRING in the codec).
            ArrayList<String>(set.size).apply { for (e in set) add(e.name) }
        } catch (t: Throwable) {
            NSLog("$TAG enumSetSaver: encode failed -> reset (${t.message})")
            null
        }
    },
    restore = { saved ->
        try {
            @Suppress("UNCHECKED_CAST")
            val names = saved as List<String>
            // Unknown names are dropped.
            val out = LinkedHashSet<E>(names.size)
            for (name in names) values.firstOrNull { it.name == name }?.let { out.add(it) }
            out
        } catch (t: Throwable) {
            NSLog("$TAG enumSetSaver: decode failed -> reset (${t.message})")
            null
        }
    },
)

/**
 * `MutableState<Set<E>>` counterpart of [hotswanEnumSetSaver], restoring into a fresh
 * `mutableStateOf<Set<E>>`.
 */
public fun <E : Enum<E>> hotswanEnumSetStateSaver(values: Array<E>): Saver<MutableState<Set<E>>, Any> = Saver(
    save = { state ->
        try {
            val set = state.value
            ArrayList<String>(set.size).apply { for (e in set) add(e.name) }
        } catch (t: Throwable) {
            NSLog("$TAG enumSetStateSaver: encode failed -> reset (${t.message})")
            null
        }
    },
    restore = { saved ->
        try {
            @Suppress("UNCHECKED_CAST")
            val names = saved as List<String>
            val out = LinkedHashSet<E>(names.size)
            for (name in names) values.firstOrNull { it.name == name }?.let { out.add(it) }
            // Explicit `Set<E>`: `MutableState` is invariant.
            mutableStateOf<Set<E>>(out)
        } catch (t: Throwable) {
            NSLog("$TAG enumSetStateSaver: decode failed -> reset (${t.message})")
            null
        }
    },
)
