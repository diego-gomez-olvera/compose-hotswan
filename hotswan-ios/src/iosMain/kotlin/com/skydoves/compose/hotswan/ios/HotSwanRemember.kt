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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import platform.Foundation.NSLog

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/** Bounds [isRestoreCompatible]'s recursion; deeper payloads are admitted. */
private const val MAX_RESTORE_DEPTH = 8

/**
 * Unsupported proof of concept: a plain `remember` that survives a warm-restart reload under an
 * explicit, edit-stable [key]. It is `rememberSaveable` keyed by [key] on the registry that
 * [HotSwanReloadableRoot] persists.
 *
 * On first composition [restoreOrInit] transplants a persisted value into a fresh `init()` holder;
 * the value is then registered for saving if it is codec-encodable or exactly lowerable by
 * [HotSwanDomainState]. Anything else (a `Job`, a `Flow`, a live handle) resets to `init()`.
 *
 * No compiler pass emits calls to this function; it stays because it is published API.
 *
 * @param key an explicit, edit-stable identity for this slot.
 */
@Deprecated(
    message = "Unsupported experimental entry point. No compiler pass emits a call to it and it sits outside " +
        "the guarantees of the automatic promotion path, which already carries plain `remember` of " +
        "serializable shapes with no source change. Structural-edit key loss has no supported " +
        "one-liner today — see the State section of hotswan-ios/README.md.",
)
@Composable
fun <T> hotswanRemember(key: String, init: () -> T): T {
    val registry = LocalSaveableStateRegistry.current

    // Keyed on [key] so the slot is reused while the key holds.
    val value: T = remember(key) { restoreOrInit(registry, key, init) }

    // Register encodable values for saving, once per (registry, key).
    if (registry != null) {
        DisposableEffect(registry, key) {
            // The domain-object ladder lets a plain `remember` of an app object survive too.
            val form = toSaveForm(value)
            val encodable = HotSwanStateCodec.isEncodable(form) ||
                HotSwanDomainState.isExactlyLowerable(form)
            NSLog(
                "$TAG hotswanRemember key='$key' -> ${describe(value)} encodable=$encodable" +
                    if (encodable) " (registered for save)" else " (FLOOR: not persisted, will reset)",
            )
            val entry = if (encodable) registry.registerProvider(key) { toSaveForm(value) } else null
            onDispose { entry?.unregister() }
        }
    }
    return value
}

/**
 * Reconstructs the value for [key], transplanting it into a fresh `init()` holder so the runtime
 * type matches what the caller wrote. Returns a cold `init()` when nothing was restored.
 */
internal fun <T> restoreOrInit(registry: SaveableStateRegistry?, key: String, init: () -> T): T {
    val restored = registry?.consumeRestored(key) ?: return init()
    val template = init()
    // The casts below are unchecked (`T` is erased), so a payload of the wrong type would crash the
    // first frame after the swap (for example after editing `remember { 0 }` to `remember { "" }`).
    // Only payloads [isRestoreCompatible] with the fresh `init()` value are admitted; otherwise the
    // template is returned as is.
    @Suppress("UNCHECKED_CAST")
    return try {
        when (template) {
            // A `mutableStateOf(x)`: reuse the fresh state, seed its value with the restored inner.
            is MutableState<*> -> {
                if (isRestoreCompatible(template.value, restored)) {
                    (template as MutableState<Any?>).value = restored
                }
                template
            }
            // Check the payload before touching the list, so a refusal keeps the `init()` contents.
            is MutableList<*> -> {
                if (restored is List<*> && isRestoreCompatible(template, restored)) {
                    (template as MutableList<Any?>).apply {
                        clear()
                        addAll(restored)
                    }
                }
                template
            }
            // Without this branch the decoded `LinkedHashMap` itself would be returned where the
            // call site expects a `SnapshotStateMap`.
            is MutableMap<*, *> -> {
                if (restored is Map<*, *> && isRestoreCompatible(template, restored)) {
                    (template as MutableMap<Any?, Any?>).apply {
                        clear()
                        putAll(restored)
                    }
                }
                template
            }
            // A primitive, String or enum leaf.
            else -> if (isRestoreCompatible(template, restored)) restored as T else template
        }
    } catch (t: Throwable) {
        NSLog("$TAG hotswanRemember key='$key': restore failed -> init() (${t.message})")
        template
    }
}

/**
 * Whether [restored] can safely stand in for [template], the value `init()` just produced.
 *
 * Runtime-class identity, widened for containers whose decoded class differs (`emptyList()`
 * restores as an `ArrayList`). Container elements are checked recursively against some element of
 * the template, because `ArrayList<Int>` and `ArrayList<String>` share a class. A `null` template
 * admits any payload and an empty template container admits any elements, having no type to
 * compare.
 */
internal fun isRestoreCompatible(template: Any?, restored: Any?): Boolean =
    isRestoreCompatible(template, restored, depth = 0)

private fun isRestoreCompatible(template: Any?, restored: Any?, depth: Int): Boolean = when {
    depth > MAX_RESTORE_DEPTH -> true // see [MAX_RESTORE_DEPTH]
    template == null -> true // no type information to compare against
    restored == null -> false // would crash a non-null-typed read
    // Containers before the class-identity check, which cannot see elements.
    template is List<*> -> restored is List<*> && elementsCompatible(template, restored, depth)
    template is Set<*> -> restored is Set<*> && elementsCompatible(template, restored, depth)
    template is Map<*, *> -> restored is Map<*, *> && entriesCompatible(template, restored, depth)
    template::class == restored::class -> true
    else -> false
}

/**
 * Every [restored] element must match some [template] element (any order, since a heterogeneous
 * template can restore reordered). An empty template admits everything.
 */
private fun elementsCompatible(template: Collection<*>, restored: Collection<*>, depth: Int): Boolean =
    template.isEmpty() ||
        restored.all { r -> template.any { t -> isRestoreCompatible(t, r, depth + 1) } }

/** [elementsCompatible] for maps: each entry must match some template entry in key and value. */
private fun entriesCompatible(template: Map<*, *>, restored: Map<*, *>, depth: Int): Boolean =
    template.isEmpty() ||
        restored.all { (k, v) ->
            template.any { (tk, tv) ->
                isRestoreCompatible(tk, k, depth + 1) && isRestoreCompatible(tv, v, depth + 1)
            }
        }

/**
 * The codec-facing save form of a remembered [value]: a `MutableState`'s inner value, a copy of a
 * `List`, or the value itself.
 */
internal fun toSaveForm(value: Any?): Any? = when (value) {
    is MutableState<*> -> value.value
    is List<*> -> value.toList()
    else -> value
}

private fun describe(value: Any?): String = when (value) {
    is MutableState<*> -> "MutableState(${value.value})"
    is List<*> -> "List(${value.size})=$value"
    else -> value?.let { "${it::class.simpleName}=$it" } ?: "null"
}
