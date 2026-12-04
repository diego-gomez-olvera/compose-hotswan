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
import androidx.savedstate.SavedState
import platform.Foundation.NSLog

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * `lower()` and `lift()`: how app-defined domain objects cross a Kotlin/Native warm restart without
 * changing the state codec.
 *
 * ```
 *  save:     performSave() ─► lower() ─► HotSwanStateCodec.encode ─► bytes on disk
 *  restore:  bytes ─► HotSwanStateCodec.decode ─► lift() ─► SaveableStateRegistry(restoredValues)
 * ```
 *
 * [lower] replaces each domain object the [HotSwanDomainCodecs] ladder recognises with a sentinel
 * `String`, which the codec always round-trips, and [lift] rebuilds it in the new image. Only the
 * leaves of the user's save form change; Compose then runs the user's own `restore` unmodified,
 * which works because runtime-saveable does no type check before `saver.restore`. The one exception
 * is `mutableStateSaver.restore`, which needs a `SnapshotMutableState`, so [lift] rebuilds states
 * with `mutableStateOf(...)`.
 *
 * A value the ladder cannot carry is left for the codec to drop. A sentinel this image cannot lift
 * drops its whole enclosing slot to `null` (never a collection with null holes, which would crash
 * the first typed read), except in a multi-scope container (a `SaveableStateHolder` map), where
 * only the failing scope is lost.
 */
internal object HotSwanDomainState {

    /**
     * Wire constant marking a lowered domain object in the save form; part of the on-disk
     * `hotswan_state.bin` format. NUL-delimited so it cannot collide with a user string. A string
     * with this prefix that does not parse drops its slot rather than reaching the app as a raw
     * string.
     */
    const val SENTINEL: String = "\u0000HSDOMAIN\u0000"

    private const val SEP: Char = '\u0000'

    /** Bounds a pathological save tree; Compose save forms are shallow. */
    private const val MAX_DEPTH = 32

    /** Marks a subtree this image could not rebuild; never escapes this object. */
    private object LiftFailed

    /** Distinct lift failures, deduped like the codec's drop tally. */
    private val liftFailures = LinkedHashMap<String, Int>()

    /** Save-side losses the ladder itself caused, deduped per distinct reason. */
    private val saveLosses = LinkedHashMap<String, Int>()

    // Save side.

    /**
     * Rewrites one `performSave()` tree so every recognised domain object becomes a sentinel.
     * Returns the same instance when nothing needs lowering, so the common case allocates nothing.
     */
    fun lower(tree: Map<String, List<Any?>>): Map<String, List<Any?>> {
        if (tree.isEmpty()) return tree
        // Fast path: a tree the codec already round-trips needs no walk (the usual case).
        if (tree.values.all { slot -> slot.all { HotSwanStateCodec.isEncodable(it) } }) return tree
        var changed = false
        val out = LinkedHashMap<String, List<Any?>>(tree.size)
        for ((k, slot) in tree) {
            val lowered = lowerSlot(slot, 0)
            if (lowered !== slot) changed = true
            out[k] = lowered
        }
        return if (changed) out else tree
    }

    /** A Compose multi-provider save slot: always kept element-wise (see `putProviderSlot`). */
    private fun lowerSlot(slot: List<Any?>, depth: Int): List<Any?> {
        var changed = false
        val out = ArrayList<Any?>(slot.size)
        for (e in slot) {
            val lowered = lowerValue(e, depth + 1)
            if (lowered !== e) changed = true
            out += lowered
        }
        return if (changed) out else slot
    }

    /**
     * Lowers one save-form value, returning the same instance when nothing inside needed lowering.
     * Values the codec already encodes are never touched.
     */
    fun lowerValue(v: Any?, depth: Int = 0): Any? {
        if (v == null || depth > MAX_DEPTH) return v
        if (HotSwanStateCodec.isEncodable(v)) return v
        return when (v) {
            is MutableState<*> -> {
                val inner = lowerValue(v.value, depth + 1)
                // Re-wrap only when the inner value changed.
                if (inner === v.value) v else mutableStateOf(inner)
            }
            is List<*> -> {
                var changed = false
                val out = ArrayList<Any?>(v.size)
                for (e in v) {
                    val lowered = lowerValue(e, depth + 1)
                    if (lowered !== e) changed = true
                    out += lowered
                }
                if (changed) out else v
            }
            is Set<*> -> {
                var changed = false
                val out = LinkedHashSet<Any?>(v.size)
                for (e in v) {
                    val lowered = lowerValue(e, depth + 1)
                    if (lowered !== e) changed = true
                    out += lowered
                }
                // Lowering must not merge two distinct elements (the set would restore smaller, a
                // wrong value rather than a reset); refuse and let the codec drop it.
                if (out.size != v.size) {
                    noteNonInjective(v.firstOrNull { !HotSwanStateCodec.isEncodable(it) })
                    v
                } else if (changed) {
                    out
                } else {
                    v
                }
            }
            is Map<*, *> -> {
                // Keys are lowered too, so a `SaveableStateHolder` keyed by route objects survives.
                var changed = false
                val out = LinkedHashMap<Any?, Any?>(v.size)
                for ((k, value) in v) {
                    val lk = lowerValue(k, depth + 1)
                    // Two keys distinct by `equals` can lower to the same string (a route without
                    // `equals` pushed twice). Merging them would restore one destination with
                    // another's state, so refuse the whole map.
                    if (lk !== k && out.containsKey(lk)) {
                        noteNonInjective(k)
                        return v
                    }
                    val lv = lowerValue(value, depth + 1)
                    if (lk !== k || lv !== value) changed = true
                    out[lk] = lv
                }
                if (changed) out else v
            }
            // Not rewritten: a `SavedState` is already primitives (kotlinx-serialization's
            // `SavedStateEncoder`), and the only supported object array is `Array<String>`.
            is Array<*> -> v
            is SavedState -> v
            else -> HotSwanDomainCodecs.forValue(v)?.let { codec ->
                runCatching { SENTINEL + codec.rung + SEP + codec.typeId + SEP + codec.encode(v) }
                    .getOrElse { t ->
                        // Deduped: a deterministically throwing serializer would log every tick.
                        noteSaveLoss(
                            "lowering '${v::class.simpleName}' threw ${t::class.simpleName}",
                            "its state cannot be written; that slot falls back to init()",
                        )
                        v
                    }
            } ?: v
        }
    }

    /**
     * True if [v] can cross a reload exactly, that is through rung 1 (every `@Serializable` field).
     * `hotswanRemember` registers a plain `remember` only in that case: rung 2 rebuilds only
     * constructor parameters and `var`s, which could restore a partial shell where the user's
     * `init()` would otherwise run. Runs quietly, since such a refusal is not a save-side loss.
     */
    fun isExactlyLowerable(v: Any?): Boolean = when {
        v == null -> false
        HotSwanStateCodec.isEncodable(v) -> false
        v is List<*> -> v.isNotEmpty() && v.all { HotSwanStateCodec.isEncodable(it) || isExactlyLowerable(it) }
        v is Set<*> -> v.isNotEmpty() && v.all { HotSwanStateCodec.isEncodable(it) || isExactlyLowerable(it) }
        else -> HotSwanDomainCodecs.forValue(v, note = false)?.rung == RUNG_SERIALIZER
    }

    // Restore side.

    /**
     * Rebuilds the domain objects in a freshly decoded tree. Any throw is contained (returning
     * `null`), because this runs on the first frame, where an escape would crash the app.
     */
    fun lift(tree: Map<String, List<Any?>>?): Map<String, List<Any?>>? {
        if (tree.isNullOrEmpty()) return tree
        return runCatching {
            var changed = false
            val out = LinkedHashMap<String, List<Any?>>(tree.size)
            for ((k, slot) in tree) {
                // Top-level values are multi-provider slots (see [liftProviderSlot]).
                val lifted = liftProviderSlot(slot, 0)
                if (lifted !== slot) changed = true
                out[k] = lifted
            }
            if (changed) out else tree
        }.getOrElse { t ->
            NSLog("$TAG domain: lift threw ${t::class.simpleName}: ${t.message} -> restoring nothing")
            null
        }
    }

    /** Lifts one decoded value, or returns [LiftFailed] when this image cannot rebuild it. */
    private fun liftValue(v: Any?, depth: Int): Any? {
        if (v == null || depth > MAX_DEPTH) return v
        return when (v) {
            is String -> if (!v.startsWith(SENTINEL)) v else liftSentinel(v)
            is MutableState<*> -> {
                val inner = liftValue(v.value, depth + 1)
                when {
                    // Never hand back a live `mutableStateOf(null)` (as the codec's
                    // T_MUTABLE_STATE).
                    inner === LiftFailed -> LiftFailed
                    inner === v.value -> v
                    else -> mutableStateOf(inner)
                }
            }
            is List<*> -> {
                var changed = false
                val out = ArrayList<Any?>(v.size)
                for (e in v) {
                    val l = liftValue(e, depth + 1)
                    if (l === LiftFailed) return LiftFailed
                    if (l !== e) changed = true
                    out += l
                }
                if (changed) out else v
            }
            is Set<*> -> {
                var changed = false
                val out = LinkedHashSet<Any?>(v.size)
                for (e in v) {
                    val l = liftValue(e, depth + 1)
                    if (l === LiftFailed) return LiftFailed
                    if (l !== e) changed = true
                    out += l
                }
                if (changed) out else v
            }
            is Map<*, *> -> liftMap(v, depth)
            else -> v
        }
    }

    /**
     * A map is either a multi-scope container (`SaveableStateHolder` or registry save map), whose
     * entries are independent scopes and fail individually, or a user `Saver`'s save form, whose
     * entries are fields of one value and fail together.
     */
    private fun liftMap(v: Map<*, *>, depth: Int): Any? {
        // A registry save map's values are multi-provider slots, lifted element-wise like the
        // top-level ones (mirrors the codec's `putProviderSlot`).
        val isRegistrySaveMap = v.isNotEmpty() && v.values.all { it is List<*> }
        // `null` values are tolerated: the codec may already have dropped one scope to `T_NULL`.
        val isMultiScopeContainer = isRegistrySaveMap ||
            (v.isNotEmpty() && v.values.all { it is Map<*, *> || it == null })
        var changed = false
        val out = LinkedHashMap<Any?, Any?>(v.size)
        for ((k, value) in v) {
            val lk = liftValue(k, depth + 1)
            val lv = if (isRegistrySaveMap) {
                liftProviderSlot(value as List<*>, depth + 1)
            } else {
                liftValue(value, depth + 1)
            }
            if (lk === LiftFailed || lv === LiftFailed) {
                if (!isMultiScopeContainer) return LiftFailed
                changed = true
                continue
            }
            if (lk !== k || lv !== value) changed = true
            out[lk] = lv
        }
        return if (changed) out else v
    }

    /**
     * Lifts a multi-provider save slot: a position that cannot be rebuilt becomes `null` (its
     * `rememberSaveable` falls back to `init()`) without shifting its siblings. Never [LiftFailed].
     */
    private fun liftProviderSlot(slot: List<*>, depth: Int): List<Any?> {
        var changed = false
        val out = ArrayList<Any?>(slot.size)
        for (e in slot) {
            val l = liftValue(e, depth + 1)
            val v = if (l === LiftFailed) null else l
            if (v !== e) changed = true
            out += v
        }
        return if (changed) out else slot
    }

    /** Parses `SENTINEL rung SEP typeId SEP payload` and rebuilds the value, or [LiftFailed]. */
    private fun liftSentinel(s: String): Any? {
        val body = s.substring(SENTINEL.length)
        if (body.length < 2 || body[1] != SEP) return noteLiftFailure("malformed sentinel", s)
        val rung = body[0]
        val idEnd = body.indexOf(SEP, startIndex = 2)
        if (idEnd < 0) return noteLiftFailure("malformed sentinel", s)
        val typeId = body.substring(2, idEnd)
        val payload = body.substring(idEnd + 1)
        val codec = HotSwanDomainCodecs.forId(rung, typeId)
            ?: return noteLiftFailure(
                if (rung == RUNG_SERIALIZER) {
                    // Name the exact one-line remedy.
                    "'$typeId' has no registered serializer in THIS image. Call " +
                        "hotSwanRegisterDomainType(${typeId.substringAfterLast('.')}.serializer()) " +
                        "BEFORE the first HotSwanReloadableRoot composition (the restore runs in its " +
                        "first frame, so a LaunchedEffect-time registration is too late)"
                } else {
                    "'$typeId' is not an ObjC-exported class of THIS image"
                },
                s,
            )
        return runCatching { codec.decode(payload) }.getOrElse {
            // Static dedup key: exception messages embed payload fragments.
            noteLiftFailure(
                "'$typeId' decode threw ${it::class.simpleName}",
                detail = it.message,
            )
        } ?: noteLiftFailure("'$typeId' decoded to null")
    }

    private fun noteLiftFailure(reason: String, detail: String? = null): Any {
        val n = (liftFailures[reason] ?: 0) + 1
        liftFailures[reason] = n
        if (n == 1) {
            NSLog(
                "$TAG domain: restore dropped a saved value — $reason" +
                    (detail?.let { " ($it)" } ?: "") +
                    ". That slot falls back to init() (reported once per reason).",
            )
        }
        return LiftFailed
    }

    /** A save-side loss the ladder caused, tallied so `refusalSummary` reports both halves. */
    private fun noteSaveLoss(reason: String, consequence: String) {
        val n = (saveLosses[reason] ?: 0) + 1
        saveLosses[reason] = n
        if (n == 1) NSLog("$TAG domain: $reason — $consequence (reported once per reason)")
    }

    private fun noteNonInjective(sample: Any?) = noteSaveLoss(
        "two distinct '${sample?.let { it::class.simpleName } ?: "?"}' values lower to the same form",
        "keeping them apart is not possible, so that whole collection is left for the codec to drop " +
            "rather than restored with entries merged",
    )

    /**
     * Distinct kinds of ladder loss so far, polled by the save loop like
     * [HotSwanStateCodec.dropKindCount]. A restore-side failure produces no codec drop, so this is
     * what surfaces it.
     */
    fun lossKindCount(): Int = liftFailures.size + saveLosses.size

    // Diagnostics.

    /**
     * One line naming types that could not be saved and sentinels that could not be restored, or
     * `null` when nothing was lost.
     */
    fun refusalSummary(): String? {
        val ladder = if (saveLosses.isEmpty()) {
            null
        } else {
            saveLosses.entries.take(6).joinToString("; ") { "${it.key} x${it.value}" }
        }
        val save = listOfNotNull(HotSwanDomainCodecs.refusalSummary(), ladder)
            .joinToString("; ").ifEmpty { null }
        val restore = if (liftFailures.isEmpty()) {
            null
        } else {
            liftFailures.entries.take(6).joinToString("; ") { "${it.key} ×${it.value}" }
        }
        return when {
            save != null && restore != null -> "not saveable [$save]; not restorable [$restore]"
            save != null -> "not saveable [$save]"
            restore != null -> "not restorable [$restore]"
            else -> null
        }
    }

    /** Test seam: a freshly loaded image starts with an empty tally. */
    fun resetStats() {
        liftFailures.clear()
        saveLosses.clear()
        HotSwanDomainCodecs.reset()
    }
}
