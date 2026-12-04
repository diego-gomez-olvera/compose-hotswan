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
import androidx.savedstate.read
import androidx.savedstate.savedState
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSLog
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.posix.memcpy

/** Unified log tag; the validation harness greps device logs for this string. */
private const val TAG = "HOTSWAN"

/**
 * The Kotlin/Native serializer for Compose's official save form, `Map<String, List<Any?>>`: the exact shape
 * `SaveableStateRegistry.performSave()` produces and `SaveableStateRegistry(restoredValues, …)` consumes.
 * Kotlin/Native has no Parcel or Bundle, so this is a compact, self-describing TLV (type-length-value)
 * binary encoding over the closed set of leaf types Compose `Saver`s reduce state to:
 *
 *   null · Boolean · Char · Int · Long · Float · Double · String · List<of-those> · Set<of-those> ·
 *   Map<of-those> · MutableState<of-those> · the typed arrays (Int/Long/Float/Double/Boolean/Char/String) ·
 *   SavedState
 *
 * The standard `Saver`s emit only these shapes: autoSaver, `listSaver`, `mapSaver`, `LazyListState.Saver`
 * (`[Int, Int]`), and `rememberSerializable`, whose save form is an `androidx.savedstate.SavedState` holding
 * what `SavedStateEncoder` emits (the primitives above, `List<Int>`/`List<String>`, the typed arrays and
 * nested `SavedState`s), as used by the nav3 back stack. Anything outside the set is dropped as `null` by
 * [encode] with a log line: lossy by design, never a crash.
 *
 * Encoding: `['H','S', version] + int32(entryCount) + entryCount × (string key + value)`, where a value is
 * `int8(tag) + payload`. All integers big-endian; floats and doubles as raw IEEE-754 bits.
 */
internal object HotSwanStateCodec {

    private const val MAGIC0 = 'H'.code
    private const val MAGIC1 = 'S'.code

    /**
     * Current writer version: 2 added [T_SAVED_STATE], [T_CHAR] and the typed-array tags, 3 added [T_SET].
     * The format is a strict superset across versions (every older tag keeps its meaning), so [decode]
     * accepts any header version in `1..VERSION`. An older reader meeting a newer file rejects it at the
     * version gate and starts fresh, a one-time graceful loss, which is why a new tag bumps the version.
     */
    private const val VERSION = 3

    /** Recursion guard for encode; Compose saved forms are shallow, this only bounds pathological input. */
    private const val MAX_DEPTH = 64

    /** How many distinct drops [dropSummary] renders before it truncates. */
    private const val MAX_SUMMARY_ENTRIES = 12

    // TLV type tags.
    private const val T_NULL = 0
    private const val T_BOOL = 1
    private const val T_INT = 2
    private const val T_LONG = 3
    private const val T_FLOAT = 4
    private const val T_DOUBLE = 5
    private const val T_STRING = 6
    private const val T_LIST = 7
    private const val T_MAP = 8

    // A Compose `MutableState`. `rememberSaveable { mutableStateOf(x) }` is saved by `mutableStateSaver`,
    // whose `save` returns `mutableStateOf(inner.save(x))`, so `performSave` yields a `MutableState`
    // wrapping the saved inner value. Encode unwraps `.value`; decode rebuilds with `mutableStateOf(...)`.
    // The equality policy is not carried (restored states use `structuralEqualityPolicy`).
    //
    // Emitted only when the inner value is encodable (see [isEncodable]). `MUTABLE_STATE(null)` must never
    // be written for a non-encodable inner value (an enum, for example): `mutableStateSaver.restore` would
    // hand the app a live `mutableStateOf(null)`, and a non-null-typed read such as `enum.ordinal` would
    // crash. [encode] writes a bare [T_NULL] instead, so `consumeRestored` yields null for that positional
    // slot and the call falls back to its `init()`, without shifting sibling slots under the same key.
    private const val T_MUTABLE_STATE = 9

    // An `androidx.savedstate.SavedState`, the save form `rememberSerializable` produces (through a
    // `KSerializer` and `encodeToSavedState`). On Kotlin/Native it is a final class wrapping a
    // `MutableMap<String, Any?>`; nav3 stores its whole back stack here (`NavState.rememberNavState`).
    // Round-tripped as its map: `int32(size)` then `size × (string key + value)`, each value recursive.
    // Decode rebuilds a real `SavedState` with `savedState(initialState = …)`, so the app's
    // `decodeFromSavedState` reads it back unchanged.
    //
    // Whole-drop, as for [T_MUTABLE_STATE]: if a `SavedState` transitively contains a value this codec
    // cannot reproduce, the entire `SavedState` becomes a bare [T_NULL]. A partial map would make a typed
    // getter (`getSavedState`, `getIntArray`, …) throw `keyOrValueNotFoundError` during restore; a whole
    // null makes `rememberSerializable` fall back to its `init`.
    private const val T_SAVED_STATE = 10

    // A `Char` (`SavedStateWriter.putChar`). Stored as its UTF-16 code unit in an int32.
    private const val T_CHAR = 11

    // Typed arrays a `SavedState` holds verbatim (`SavedStateWriter.put*Array`). They must keep their exact
    // runtime type: the reader casts with `map[key] as? IntArray` etc., and a generic [T_LIST] would decode
    // to an `ArrayList` and fail the cast. Each is `int32(size)` then the elements in their own encoding.
    // `List<Int>`/`List<String>` (`putIntList`/`putStringList`) need no tag: the reader's `as? List<…>`
    // accepts a [T_LIST]-decoded `ArrayList`.
    private const val T_INT_ARRAY = 12
    private const val T_LONG_ARRAY = 13
    private const val T_FLOAT_ARRAY = 14
    private const val T_DOUBLE_ARRAY = 15
    private const val T_BOOLEAN_ARRAY = 16
    private const val T_CHAR_ARRAY = 17
    private const val T_STRING_ARRAY = 18

    // A `Set`. `autoSaver` passes `remember { mutableStateOf(setOf(...)) }` / `remember { setOf(...) }`
    // through as its live `Set`, which is not a `List`, so [T_LIST] never matches it. Encoded like [T_LIST]
    // and decoded to a `LinkedHashSet` (insertion-ordered, so the round trip is stable). A `Set` of enum
    // elements never reaches this tag: the promoter routes `Set<enum>` through `hotswanEnumSetSaver`, which
    // reduces it to a `List<String>` of names.
    private const val T_SET = 19

    /**
     * The `canBeSaved` predicate handed to the `SaveableStateRegistry` factory.
     *
     * Lenient by design; [encode] is the real filter. Compose also calls `canBeSaved` on internal types
     * (nested `SaveableStateProvider` scope keys such as `LazyColumn`'s `DefaultLazyKey`,
     * `SnapshotMutableState` wrappers) that are bundleable on Android but not encodable here, and rejecting
     * them makes Compose throw at registration (`requireCanBeSaved`), crashing even a plain `LazyColumn`.
     */
    fun canBeSaved(value: Any): Boolean = true

    // Drop diagnostics. [encode] runs on the root's continuous save loop (about 3 times a second), and a
    // drop is a static property of the value's type rather than an event, so each distinct reason is
    // logged once per Kotlin/Native world and counted afterwards; [dropSummary] renders the tally.
    private val dropCounts = LinkedHashMap<String, Int>()

    /**
     * Logs a lossy drop at most once per distinct (reason, [path]) pair, and always counts it.
     *
     * [path] is the slot path of the drop (`"<saveKey>[i].member…"`, built by [encode]), so a lost
     * navigation back stack is distinguishable from a throwaway internal drop. It is part of the dedup key;
     * that cannot cause log spam because paths are static, bounded by the number of save slots.
     */
    private fun noteDrop(reason: String, path: String) {
        val where = if (path.isEmpty()) reason else "$reason at '$path'"
        val n = (dropCounts[where] ?: 0) + 1
        dropCounts[where] = n
        if (n == 1) NSLog("$TAG codec: $where (reported once; see the drop summary for the tally)")
    }

    /**
     * One-line tally of every distinct lossy drop this world has seen, or `null` when the save form
     * round-tripped whole. Rendered by [HotSwanReloadableRoot] alongside the key-drift report.
     */
    internal fun dropSummary(): String? {
        if (dropCounts.isEmpty()) return null
        // Capped: the tally is keyed per (reason, slot path), so a state tree with many lossy slots would
        // otherwise render one unbounded line. The first entries are the earliest-seen, which are the ones
        // present at restore time, the slots a developer is actually asking about.
        val head = dropCounts.entries.take(MAX_SUMMARY_ENTRIES).joinToString("; ") { "${it.key} ×${it.value}" }
        val more = dropCounts.size - MAX_SUMMARY_ENTRIES
        return if (more > 0) "$head (+$more more distinct drop(s))" else head
    }

    /**
     * How many distinct drop reasons this world has seen: the only part of the drop state that is an event.
     * [dropSummary]'s text embeds per-reason counts that grow on every encode, so a caller re-logging
     * whenever the summary string changes would log on every tick. Poll this instead; it changes only when
     * a new kind of state became unsaveable.
     */
    internal fun dropKindCount(): Int = dropCounts.size

    /** Test seam: forget the tally (a fresh Kotlin/Native world starts empty). */
    internal fun resetDropStats() = dropCounts.clear()

    /** True iff [v] is a directly-encodable primitive leaf (used to filter unsupported map keys). */
    private fun isLeaf(v: Any?): Boolean =
        v is Boolean || v is Int || v is Long || v is Float || v is Double || v is String

    /**
     * True if [v] round-trips through this codec with no lossy drop; mirrors [putValue]'s supported set.
     * Decides whether a [MutableState] can be restored: one with a non-encodable inner value is written as
     * a bare null rather than `MUTABLE_STATE(null)` (see [T_MUTABLE_STATE]).
     *
     * `internal` so [hotswanRemember] can pre-gate on it: a plain-`remember` value whose save form is not
     * encodable is not registered for save at all, so the next world falls back to `init()`.
     */
    internal fun isEncodable(v: Any?): Boolean = when (v) {
        null, is Boolean, is Int, is Long, is Float, is Double, is String, is Char -> true
        is IntArray, is LongArray, is FloatArray, is DoubleArray, is BooleanArray, is CharArray -> true
        is MutableState<*> -> isEncodable(v.value)
        is List<*> -> v.all { isEncodable(it) }
        // A `Set` round-trips as [T_SET] if every element is encodable. It is a `Collection` but not a
        // `List`, so it needs its own arm here and in [putValue].
        is Set<*> -> v.all { isEncodable(it) }
        is Map<*, *> -> v.entries.all { isLeaf(it.key) && isEncodable(it.value) }
        // The only object array a `SavedState` serializer emits is `Array<String>` (`putStringArray`);
        // any other `Array<*>` is out of our supported set.
        is Array<*> -> v.all { it is String }
        // A `SavedState` is encodable iff every value it holds is, checked recursively so a single
        // exotic leaf anywhere in the tree drops the whole state (see [T_SAVED_STATE]) instead of
        // corrupting it.
        is SavedState -> v.read { toMap() }.values.all { isEncodable(it) }
        else -> false
    }

    // ── encode ───────────────────────────────────────────────────────────────

    fun encode(map: Map<String, List<Any?>>): ByteArray {
        val buf = ArrayList<Byte>(256)
        buf.add(MAGIC0.toByte())
        buf.add(MAGIC1.toByte())
        buf.add(VERSION.toByte())
        buf.putInt(map.size)
        for ((k, list) in map) {
            buf.putString(k)
            // Each value is a Compose multi-provider save slot (see [putProviderSlot]), kept element-wise
            // so encodable siblings survive a non-encodable one. The save key seeds the slot path every
            // drop is attributed to (see [noteDrop]).
            buf.putProviderSlot(list, depth = 0, path = k)
        }
        return buf.toByteArray()
    }

    private fun ArrayList<Byte>.putInt(v: Int) {
        add((v ushr 24).toByte()); add((v ushr 16).toByte())
        add((v ushr 8).toByte()); add(v.toByte())
    }

    private fun ArrayList<Byte>.putLong(v: Long) {
        for (s in 56 downTo 0 step 8) add((v ushr s).toByte())
    }

    private fun ArrayList<Byte>.putString(s: String) {
        val b = s.encodeToByteArray()
        putInt(b.size)
        for (x in b) add(x)
    }

    /**
     * Encodes a Compose multi-provider save slot element-wise: the positional list
     * `SaveableStateRegistry.performSave()` produces for a key shared by several `rememberSaveable`s (stored
     * in registration order under one `currentCompositeKeyHash`). Every position is kept, so an encodable
     * sibling (a `LazyListState`/`ScrollState` `[index, offset]`, a `String`, …) survives when another
     * position under the same key is not encodable; that position becomes a bare `null`, so its
     * `rememberSaveable` falls back to `init` without shifting the others.
     *
     * A slot is never whole-dropped, at any depth (a navigation `SaveableStateHolder` nests slots as the
     * `List` values of its per-destination registry map). The whole-drop in [putValue]'s nested `List`/`Set`
     * arm is for a `listSaver` save form, which sits one level deeper, as an element of a slot.
     */
    private fun ArrayList<Byte>.putProviderSlot(slot: List<*>, depth: Int, path: String) {
        add(T_LIST.toByte()); putInt(slot.size)
        slot.forEachIndexed { i, e -> putValue(e, depth + 1, "$path[$i]") }
    }

    /**
     * A one-line label for a value about to be dropped: its type plus, for a collection, the element types
     * it holds. `List` alone does not tell a developer the lost slot was their back stack; `List<Page>×3`
     * does.
     */
    private fun describe(v: Any?): String = when (v) {
        null -> "null"
        is List<*> -> "List<" + elementTypes(v) + ">×" + v.size
        is Set<*> -> "Set<" + elementTypes(v) + ">×" + v.size
        is Map<*, *> -> "Map<" + elementTypes(v.keys) + ", " + elementTypes(v.values) + ">×" + v.size
        is Array<*> -> "Array<" + elementTypes(v.asList()) + ">×" + v.size
        else -> v::class.simpleName ?: "?"
    }

    /** The distinct simple type names in [c] (capped), e.g. `Page` or `Int|Page`. */
    private fun elementTypes(c: Collection<Any?>): String {
        if (c.isEmpty()) return "?"
        val names = LinkedHashSet<String>()
        for (e in c) {
            names += e?.let { it::class.simpleName ?: "?" } ?: "null"
            if (names.size >= 3) break
        }
        return names.joinToString("|")
    }

    private fun ArrayList<Byte>.putValue(v: Any?, depth: Int = 0, path: String = "") {
        if (depth > MAX_DEPTH) { add(T_NULL.toByte()); return }
        when (v) {
            null -> add(T_NULL.toByte())
            is Boolean -> { add(T_BOOL.toByte()); add(if (v) 1 else 0) }
            is Int -> { add(T_INT.toByte()); putInt(v) }
            is Long -> { add(T_LONG.toByte()); putLong(v) }
            is Float -> { add(T_FLOAT.toByte()); putInt(v.toRawBits()) }
            is Double -> { add(T_DOUBLE.toByte()); putLong(v.toRawBits()) }
            is String -> { add(T_STRING.toByte()); putString(v) }
            is MutableState<*> -> {
                val inner = v.value
                if (isEncodable(inner)) {
                    add(T_MUTABLE_STATE.toByte()); putValue(inner, depth + 1, path)
                } else {
                    // Non-encodable inner value (an enum, for example): a bare null, never
                    // MUTABLE_STATE(null), so restore falls back to init() instead of reading a live null
                    // state; sibling slots under the same key are unaffected.
                    noteDrop(
                        "MutableState<${describe(inner)}> not encodable -> null (restore falls back to default)",
                        path,
                    )
                    add(T_NULL.toByte())
                }
            }
            is Char -> { add(T_CHAR.toByte()); putInt(v.code) }
            is SavedState -> {
                // Round-trip only a fully encodable SavedState; otherwise a whole bare null, never a
                // partially nulled state that crashes a typed getter. See [T_SAVED_STATE].
                if (isEncodable(v)) {
                    val entries = v.read { toMap() }
                    add(T_SAVED_STATE.toByte()); putInt(entries.size)
                    for ((sk, sv) in entries) { putString(sk); putValue(sv, depth + 1, "$path.$sk") }
                } else {
                    noteDrop("SavedState has non-encodable contents -> null (restore falls back to default)", path)
                    add(T_NULL.toByte())
                }
            }
            is IntArray -> { add(T_INT_ARRAY.toByte()); putInt(v.size); for (e in v) putInt(e) }
            is LongArray -> { add(T_LONG_ARRAY.toByte()); putInt(v.size); for (e in v) putLong(e) }
            is FloatArray -> { add(T_FLOAT_ARRAY.toByte()); putInt(v.size); for (e in v) putInt(e.toRawBits()) }
            is DoubleArray -> { add(T_DOUBLE_ARRAY.toByte()); putInt(v.size); for (e in v) putLong(e.toRawBits()) }
            is BooleanArray -> { add(T_BOOLEAN_ARRAY.toByte()); putInt(v.size); for (e in v) add(if (e) 1 else 0) }
            is CharArray -> { add(T_CHAR_ARRAY.toByte()); putInt(v.size); for (e in v) putInt(e.code) }
            is Array<*> -> {
                // Only `Array<String>` is in the supported set; treat any other object array as a drop.
                if (v.all { it is String }) {
                    add(T_STRING_ARRAY.toByte()); putInt(v.size); for (e in v) putString(e as String)
                } else {
                    noteDrop("dropping unsupported object array ${describe(v)}", path)
                    add(T_NULL.toByte())
                }
            }
            is List<*> -> {
                // A nested list (depth > 0) that is not fully encodable, such as a `listSaver` save form of
                // domain objects (a navigation back stack's `List<Page>`), is whole-dropped to a bare null,
                // never a T_LIST of per-element nulls: the app's `Saver.restore` would rebuild a collection
                // of nulls whose first typed read crashes the screen. A whole null makes `rememberSaveable`
                // fall back to its `init`. The outer positional list (depth 0) is always kept element-wise
                // so independent sibling slots under one key survive unshifted.
                if (depth > 0 && !isEncodable(v)) {
                    noteDrop(
                        "${describe(v)} has a non-encodable element -> WHOLE slot dropped; that " +
                            "rememberSaveable falls back to init() (a saveable nav backstack saved this way " +
                            "returns to its start destination)",
                        path,
                    )
                    add(T_NULL.toByte())
                } else {
                    add(T_LIST.toByte()); putInt(v.size)
                    v.forEachIndexed { i, e -> putValue(e, depth + 1, "$path[$i]") }
                }
            }
            is Set<*> -> {
                // A `Set` is always a save-slot value (depth > 0). Like the nested-list case, a `Set` with a
                // non-encodable element becomes a bare null rather than a `Set<null>` that would crash the
                // first typed read.
                if (!isEncodable(v)) {
                    noteDrop(
                        "${describe(v)} has a non-encodable element -> WHOLE slot dropped " +
                            "(restore falls back to init())",
                        path,
                    )
                    add(T_NULL.toByte())
                } else {
                    add(T_SET.toByte()); putInt(v.size)
                    v.forEachIndexed { i, e -> putValue(e, depth + 1, "$path[$i]") }
                }
            }
            is Map<*, *> -> {
                // A nested `SaveableStateRegistry.performSave()` map (String key → provider-slot `List`) is
                // how a navigation `SaveableStateHolder` persists each destination's state. Its `List`
                // values are multi-provider slots, so they are kept element-wise via [putProviderSlot], not
                // whole-dropped like a `listSaver` save form. Detected structurally: a non-empty map whose
                // values are all `List` (a `mapSaver` map carries non-`List` values). Computed on the full
                // map, before key filtering, so an exotic-keyed entry cannot change the verdict.
                val isRegistrySaveMap = v.isNotEmpty() && v.values.all { it is List<*> }
                // Entries whose key is not a serializable leaf cannot round-trip: a nested
                // `SaveableStateProvider` scope key (`LazyColumn`'s `DefaultLazyKey`, a route object) is a
                // live object this codec cannot rebuild.
                val entries = v.entries.filter { isLeaf(it.key) }
                val droppedKeys = v.size - entries.size
                // Whole-drop discipline, applied to maps. A map reaches this arm as one of two things:
                //  · a multi-scope container: a `SaveableStateHolder`'s `destinationKey -> registrySaveMap`
                //    (values are `Map`s) or a registry save map (values are `List`s). Its entries are
                //    independent save scopes, like the positional slots [putProviderSlot] keeps, so it stays
                //    entry-wise: dropping one destination costs only that destination its state.
                //  · a user `Saver`'s save form (anything else, such as a `mapSaver` map of plain values).
                //    Its entries are fields of one value, and a map with fields missing would restore a
                //    half-populated object, so it whole-drops to a bare null and `rememberSaveable` falls
                //    back to `init()`.
                // Both branches record the loss.
                val isMultiScopeContainer = isRegistrySaveMap ||
                    (v.isNotEmpty() && v.values.all { it is Map<*, *> })
                if (droppedKeys > 0 && !isMultiScopeContainer) {
                    noteDrop(
                        "${describe(v)} has $droppedKeys entr" + (if (droppedKeys == 1) "y" else "ies") +
                            " with a non-encodable KEY -> WHOLE slot dropped (a partially-filled map " +
                            "would restore fields the app never saved; restore falls back to init())",
                        path,
                    )
                    add(T_NULL.toByte())
                    return
                }
                if (droppedKeys > 0) {
                    noteDrop(
                        "$droppedKeys of ${v.size} save scope(s) have a non-encodable KEY " +
                            "(${elementTypes(v.keys)}) -> those scopes reset; the rest are kept",
                        path,
                    )
                }
                add(T_MAP.toByte()); putInt(entries.size)
                for (e in entries) {
                    putValue(e.key, depth + 1, path)
                    val childPath = "$path.${e.key}"
                    if (isRegistrySaveMap) putProviderSlot(e.value as List<*>, depth + 1, childPath)
                    else putValue(e.value, depth + 1, childPath)
                }
            }
            // The lenient canBeSaved lets non-serializable internals reach this point; drop them as null so
            // the file never carries garbage.
            else -> {
                noteDrop("dropping non-serializable value of type ${describe(v)}", path)
                add(T_NULL.toByte())
            }
        }
    }

    // ── decode ───────────────────────────────────────────────────────────────

    fun decode(bytes: ByteArray): Map<String, List<Any?>>? {
        if (bytes.size < 7) return null
        val c = Cursor(bytes)
        if (c.u8() != MAGIC0 || c.u8() != MAGIC1) return null
        // Accept any version we still understand. The format is a strict superset across 1..VERSION, so
        // an older file parses verbatim (it simply carries none of the newer tags).
        val v = c.u8()
        if (v < 1 || v > VERSION) return null
        // Bounded BEFORE allocating: each entry is at least an int32 key length + a value tag.
        val n = c.count(5)
        val out = LinkedHashMap<String, List<Any?>>(n)
        repeat(n) {
            val key = c.string()
            val value = c.value()
            @Suppress("UNCHECKED_CAST")
            out[key] = (value as? List<Any?>) ?: emptyList()
        }
        return out
    }

    /**
     * Bounded, index-checked reader: a truncated or corrupt state file must fail, never crash.
     *
     * A file cut short by a kill during a save, or one with a garbage length or count, must not walk off the
     * end of the array, and a hostile declared count must not reach `ArrayList(n)` / `IntArray(n)`, which
     * would allocate (risking an out-of-memory kill) before anything is read. So every read is preceded by a
     * `need`, and every declared element count is bounded by the bytes that could hold it before a single
     * element is allocated, the same shape as [HotSwanRecipeReader] and the count guards in
     * [HotSwanObjCDomainCodec].
     */
    private class Cursor(val a: ByteArray) {
        var i = 0

        /** Bytes not yet consumed. */
        fun remaining(): Int = a.size - i

        /** Refuses, with a descriptive message, a read that would run past the end of the buffer. */
        private fun need(n: Int) {
            if (n < 0 || n > remaining()) {
                throw IllegalStateException(
                    "the state file is truncated or corrupt: a field wants $n more byte(s) at offset $i " +
                        "but only ${remaining()} remain",
                )
            }
        }

        /**
         * Read a declared element count and refuse one that cannot possibly fit in the bytes that remain.
         * [bytesPerElement] is the element's minimum encoded size (1 = "at least a type tag"), so the
         * bound is conservative: it only ever rejects a count that is provably a lie.
         */
        fun count(bytesPerElement: Int): Int {
            val n = int()
            if (n < 0 || n.toLong() * bytesPerElement.toLong() > remaining().toLong()) {
                throw IllegalStateException(
                    "the state file is truncated or corrupt: it declares $n element(s) of >= " +
                        "$bytesPerElement byte(s) at offset $i but only ${remaining()} byte(s) remain",
                )
            }
            return n
        }

        fun u8(): Int {
            need(1)
            return a[i++].toInt() and 0xFF
        }

        fun int(): Int {
            need(4)
            return (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()
        }

        fun long(): Long {
            need(8)
            var r = 0L
            repeat(8) { r = (r shl 8) or u8().toLong() }
            return r
        }

        fun string(): String {
            val len = int()
            need(len)
            val b = a.copyOfRange(i, i + len)
            i += len
            return b.decodeToString()
        }

        fun value(): Any? = when (u8()) {
            T_NULL -> null
            T_BOOL -> u8() != 0
            T_INT -> int()
            T_LONG -> long()
            T_FLOAT -> Float.fromBits(int())
            T_DOUBLE -> Double.fromBits(long())
            T_STRING -> string()
            T_MUTABLE_STATE -> mutableStateOf(value())
            T_LIST -> {
                val n = count(1) // each element is at least its type tag
                ArrayList<Any?>(n).apply { repeat(n) { add(value()) } }
            }
            T_SET -> {
                // Rebuild as a LinkedHashSet so insertion order (hence the encoded order) is preserved;
                // `autoSaver.restore` hands this back typed `Set<T>`, the call-site type (no CCE).
                val n = count(1)
                LinkedHashSet<Any?>(n).apply { repeat(n) { add(value()) } }
            }
            T_MAP -> {
                val n = count(2) // each entry is at least a key tag + a value tag
                LinkedHashMap<Any?, Any?>(n).apply { repeat(n) { put(value(), value()) } }
            }
            T_CHAR -> int().toChar()
            T_SAVED_STATE -> {
                val n = count(5) // each entry is at least an int32 key length + a value tag
                val m = LinkedHashMap<String, Any?>(n)
                repeat(n) { val k = string(); m[k] = value() }
                // Rebuild a real SavedState whose backing map holds exactly the decoded values, so the
                // app's typed getters / `decodeFromSavedState` read them back unchanged. Positional arg
                // resolves to the `savedState(initialState: Map, …)` overload (a LinkedHashMap is not a
                // SavedState, so the other overload never applies).
                savedState(m)
            }
            T_INT_ARRAY -> { val n = count(4); IntArray(n) { int() } }
            T_LONG_ARRAY -> { val n = count(8); LongArray(n) { long() } }
            T_FLOAT_ARRAY -> { val n = count(4); FloatArray(n) { Float.fromBits(int()) } }
            T_DOUBLE_ARRAY -> { val n = count(8); DoubleArray(n) { Double.fromBits(long()) } }
            T_BOOLEAN_ARRAY -> { val n = count(1); BooleanArray(n) { u8() != 0 } }
            T_CHAR_ARRAY -> { val n = count(4); CharArray(n) { int().toChar() } }
            T_STRING_ARRAY -> { val n = count(4); Array(n) { string() } }
            else -> null
        }
    }

    // ── file IO (NSData) ───────────────────────────────────────────────────────

    fun writeToFile(path: String, map: Map<String, List<Any?>>): Boolean =
        writeBytesToFile(path, try { encode(map) } catch (t: Throwable) {
            NSLog("$TAG codec: encode for $path failed: ${t.message}")
            return false
        })

    /**
     * Writes already-encoded bytes. Split from [writeToFile] so the caller can encode once, compare with what
     * it last wrote, and skip the syscall when nothing changed, which is most ticks of the save loop.
     */
    fun writeBytesToFile(path: String, bytes: ByteArray): Boolean = try {
        bytes.toNSData().writeToFile(path, atomically = true)
    } catch (t: Throwable) {
        NSLog("$TAG codec: writeToFile($path) failed: ${t.message}")
        false
    }

    /**
     * Reads the whole saved tree back, or `null` when there is nothing to read.
     *
     * A file that exists but cannot be read is a total state loss, so it is recorded through [noteDrop] like
     * any dropped leaf; [dropSummary] then carries it and the root's "why did my state reset?" report
     * ([HotSwanStateDiagnostics.describeStateLoss]) renders it. An absent file is not a drop: a cold launch
     * deletes it on purpose, and the first run never had one.
     */
    fun readFromFile(path: String): Map<String, List<Any?>>? {
        val data = NSData.dataWithContentsOfFile(path) ?: return null
        return try {
            decode(data.toByteArray()) ?: run {
                noteDrop(
                    "the saved state file could not be decoded (wrong magic, or a format version this " +
                        "build does not understand) -> ALL saved state dropped, every slot falls back to init",
                    path,
                )
                null
            }
        } catch (t: Throwable) {
            noteDrop(
                "reading the saved state file failed (${t.message}) -> ALL saved state dropped, every " +
                    "slot falls back to init",
                path,
            )
            null
        }
    }

    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    private fun ByteArray.toNSData(): NSData {
        if (isEmpty()) return NSData()
        return usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = size.convert())
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun NSData.toByteArray(): ByteArray {
        val n = length.toInt()
        if (n == 0) return ByteArray(0)
        val out = ByteArray(n)
        out.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, length.convert()) }
        return out
    }
}

/**
 * Default on-device path for the reload-survival state file: the app's `Documents/hotswan_state.bin`, the
 * same directory the reload container polls for delivered frameworks, so it is writable by the active
 * (`dlopen`ed) world and readable by the next one. Falls back to the temp directory if `Documents` cannot
 * be resolved (not expected on iOS).
 */
@OptIn(ExperimentalForeignApi::class)
fun defaultHotSwanStateFilePath(): String {
    val docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String
    return (docs ?: NSTemporaryDirectory().trimEnd('/')) + "/hotswan_state.bin"
}

/**
 * Path of the warm-restart marker file. The reload container ([HotSwanReloadContainerViewController].swap)
 * writes it just before it embeds a freshly `dlopen`ed reload image, and that image's
 * [HotSwanReloadableRoot] reads and deletes it on first composition to open the crash-backstop window. A
 * file in `Documents` is used because the pre- and post-swap roots live in separate Kotlin/Native images
 * that share only the filesystem, and because it also marks an empty-state warm restart, which restores
 * nothing but still needs containment. Falls back to the temp directory if `Documents` cannot be resolved,
 * so it never actually returns null.
 */
@OptIn(ExperimentalForeignApi::class)
fun hotSwanWarmRestartMarkerPath(): String? {
    val docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String
    return (docs ?: NSTemporaryDirectory().trimEnd('/')) + "/hotswan_warm_restart"
}

