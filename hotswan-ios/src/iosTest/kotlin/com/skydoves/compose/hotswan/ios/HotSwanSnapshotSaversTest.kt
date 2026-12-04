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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for the snapshot-collection savers ([hotswanSnapshotStateListSaver] /
 * [hotswanSnapshotStateMapSaver]), the `Saver`s the promote pass injects for a plain
 * `remember { mutableStateListOf/mutableStateMapOf(...) }`. Covers: (1) `save` reduces the observable
 * snapshot collection to a plain, codec-encodable `List`/`Map`; (2) `restore` rebuilds a real
 * `SnapshotStateList`/`SnapshotStateMap` (not a plain `ArrayList`/`HashMap`, which is what `autoSaver`
 * would produce); (3) a non-encodable collection reduces to `null` (graceful whole reset, the floor);
 * and (4) the full cross-world round-trip through [HotSwanStateCodec] + [SaveableStateRegistry], the
 * byte path a warm-restart reload of a promoted snapshot-collection `remember` takes.
 */
class HotSwanSnapshotSaversTest {

    // A non-`@Serializable` element type: its collection must not be persisted (the floor).
    private class Live(@Suppress("unused") val opaque: Any = Any())

    private val scope = SaverScope { true }

    // ── List saver ─────────────────────────────────────────────────────────────
    @Test fun listSaverReducesToPlainListAndRestoresSnapshotList() {
        val saver = hotswanSnapshotStateListSaver<Int>(Int::class)
        val saved = with(saver) { scope.save(mutableStateListOf(1, 2, 3)) }
        assertEquals(listOf(1, 2, 3), saved)              // reduced to a plain, codec-encodable List
        assertTrue(saved !is SnapshotStateList<*>)        // not the live snapshot object (what autoSaver would keep)

        // `restore` returns `SnapshotStateList<Int>` (statically the call-site type, not a plain
        // ArrayList as autoSaver would leak); assert the contents round-tripped intact.
        val restored = saver.restore(saved!!)
        assertEquals(listOf(1, 2, 3), restored!!.toList())
    }

    @Test fun listSaverReturnsNullForNonEncodableElements() {
        val saver = hotswanSnapshotStateListSaver<Live>(Live::class)
        // A non-serializable element: save returns null, so rememberSaveable falls back to init (reset).
        assertNull(with(saver) { scope.save(mutableStateListOf(Live())) })
    }

    // ── Map saver ──────────────────────────────────────────────────────────────
    @Test fun mapSaverReducesToPlainMapAndRestoresSnapshotMap() {
        val saver = hotswanSnapshotStateMapSaver<String, Int>(String::class, Int::class)
        val saved = with(saver) { scope.save(mutableStateMapOf("a" to 1, "b" to 2)) }
        assertEquals(mapOf("a" to 1, "b" to 2), saved)
        assertTrue(saved !is SnapshotStateMap<*, *>)

        // `restore` returns `SnapshotStateMap<String, Int>` (the call-site type); assert contents intact.
        val restored = saver.restore(saved!!)
        assertEquals(mapOf("a" to 1, "b" to 2), restored!!.toMap())
    }

    @Test fun mapSaverReturnsNullForNonEncodableValues() {
        val saver = hotswanSnapshotStateMapSaver<String, Live>(String::class, Live::class)
        assertNull(with(saver) { scope.save(mutableStateMapOf("a" to Live())) })
    }

    // ── Full cross-world reload round-trip (registry + codec) ────────────────────
    @Test fun fullReloadRoundTripPreservesPlainSnapshotList() {
        // World 1: exactly what a promoted `rememberSaveable(saver = hotswanSnapshotStateListSaver())`
        // registers, the saver's reduced save form.
        val saver = hotswanSnapshotStateListSaver<Int>(Int::class)
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        val live1 = mutableStateListOf(1, 2, 3, 4)
        reg1.registerProvider("f") { with(saver) { scope.save(live1) } }

        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!

        // World 2: a fresh registry seeded from the file; `consumeRestored` calls `saver.restore`.
        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        val restored = saver.restore(reg2.consumeRestored("f")!!)
        assertEquals(listOf(1, 2, 3, 4), restored!!.toList())
    }

    @Test fun fullReloadRoundTripPreservesPlainSnapshotMap() {
        val saver = hotswanSnapshotStateMapSaver<String, Int>(String::class, Int::class)
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        val live1 = mutableStateMapOf("boot" to 1, "ticks" to 9)
        reg1.registerProvider("g") { with(saver) { scope.save(live1) } }

        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!

        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        val restored = saver.restore(reg2.consumeRestored("g")!!)
        assertEquals(mapOf("boot" to 1, "ticks" to 9), restored!!.toMap())
    }

    // ── The type-skew floor: wrong-shaped payloads ──────────────────────────────────────────────────
    //
    // `saved as List<T>` erases to a real checked `as List<*>`, so a payload of the wrong shape would
    // throw a `ClassCastException` out of `rememberSaveable`'s restore on the first frame after a swap,
    // where the app cannot recover. It is reachable without corruption: change
    // `remember { mutableStateListOf<Int>() }` to a `mutableStateOf(...)` (or rename the type behind the
    // slot) and the previous world's file still holds the old shape under the same key.

    @Test fun listSaverResetsInsteadOfThrowingOnAWrongShapedPayload() {
        val saver = hotswanSnapshotStateListSaver<Int>(Int::class)
        assertNull(saver.restore("this was a String last reload"), "a wrong-shaped payload must reset, not throw")
    }

    @Test fun mapSaverResetsInsteadOfThrowingOnAWrongShapedPayload() {
        val saver = hotswanSnapshotStateMapSaver<String, Int>(String::class, Int::class)
        assertNull(saver.restore(listOf(1, 2, 3)), "a wrong-shaped payload must reset, not throw")
    }

    @Test fun theGuardDoesNotSwallowAGoodRestore() {
        // The floor must not become a ceiling: a correct payload still rebuilds a real snapshot collection.
        assertEquals(
            listOf(1, 2, 3),
            hotswanSnapshotStateListSaver<Int>(Int::class).restore(listOf(1, 2, 3))!!.toList(),
        )
        assertTrue(hotswanSnapshotStateListSaver<Int>(Int::class).restore(listOf(1)) is SnapshotStateList<*>)
        val map = hotswanSnapshotStateMapSaver<String, Int>(String::class, Int::class).restore(mapOf("a" to 1))
        assertTrue(map is SnapshotStateMap<*, *>)
    }

    // ── Reload-to-reload type skew (the element/key/value witnesses) ────────────────────────────────
    //
    // The shape check above cannot see `T` (erased), so a wrong-typed payload would be planted rather
    // than refused. The skew is an ordinary edit: `mutableStateListOf<String>()` becomes
    // `mutableStateListOf<Int>()`, and the promoted `rememberSaveable` keeps the same positional slot
    // key (the promote forwards the original `remember`'s source key, normally null, so the key is
    // Compose's positional hash and carries no type), so the previous world's payload lands in the new
    // world's saver. The compiler supplies the element type as a `KClass` witness, so `restore` answers
    // `null` (this file's graceful floor) instead of planting.

    @Test fun listSaverResetsOnAnElementTypeSkew() {
        // Without the witness this would succeed, returning SnapshotStateList(value=[a, b]).
        assertNull(
            hotswanSnapshotStateListSaver<Int>(Int::class).restore(listOf("a", "b")),
            "a List<String> payload for a List<Int> slot must reset",
        )
    }

    @Test fun listSaverNeverPlantsAWrongTypedElementIntoTheCallersRead() {
        // The user-visible symptom, at the call site: a `SnapshotStateList<Int>` full of Strings would
        // make an ordinary typed read on the first frame after the swap throw `class kotlin.String
        // cannot be cast to class kotlin.Int`, where nothing catches.
        val restored: SnapshotStateList<Int>? =
            hotswanSnapshotStateListSaver<Int>(Int::class).restore(listOf("a", "b"))
        assertNull(restored, "an element-type skew must reset the slot")
        assertEquals(0, restored?.sumOf { it } ?: 0) // the typed read a planted payload would crash
    }

    @Test fun listSaverResetsWhenONLYONEElementSkews() {
        // Whole-drop discipline: a single bad element resets the whole collection rather than being
        // dropped, because a partially-restored list is exactly the corrupt state this file refuses.
        assertNull(hotswanSnapshotStateListSaver<Int>(Int::class).restore(listOf(1, 2, "three")))
    }

    @Test fun listSaverResetsOnANullElement() {
        // `isInstance(null)` is false by design: the promoter never emits a witness for a nullable
        // element type (`isPromotableSaveableType` refuses those, so the plain-remember floor applies),
        // so a null here is another world's payload, and planting it under a non-null-typed read crashes.
        assertNull(hotswanSnapshotStateListSaver<Int>(Int::class).restore(listOf(1, null)))
    }

    @Test fun mapSaverResetsOnAKeyTypeSkew() {
        // The worse case: without the witness this does not even crash; it plants a wrong-keyed map, so
        // a correctly-typed `map["a"]` silently returns null and the app renders empty state from a map
        // that is not empty.
        val restored: SnapshotStateMap<String, Int>? =
            hotswanSnapshotStateMapSaver<String, Int>(String::class, Int::class).restore(mapOf(1 to "x"))
        assertNull(restored, "a Map<Int, String> payload for a Map<String, Int> slot must reset")
        assertEquals(0, restored?.keys?.sumOf { it.length } ?: 0) // ← the typed key read
    }

    @Test fun mapSaverResetsOnAValueTypeSkew() {
        assertNull(
            hotswanSnapshotStateMapSaver<String, Int>(String::class, Int::class).restore(mapOf("a" to "x")),
            "a wrong-typed VALUE must reset too — it is the ordinary CCE in the caller's frame",
        )
    }

    @Test fun mapSaverResetsOnANullValue() {
        val saver = hotswanSnapshotStateMapSaver<String, Int>(String::class, Int::class)
        assertNull(saver.restore(mapOf("a" to null)))
    }

    // ── The witness must not become a ceiling: every legitimate restore still lands ─────────────────

    @Test fun theWitnessAdmitsEveryCodecLEAFAfterARealEncodeDecode() {
        // The witness compares the decoded runtime class, so any leaf the codec re-types on the way back
        // (a Char decoded as an Int, say) would start resetting a slot that works, a silent, permanent
        // state loss. Each line is a full save, encode, decode, restore cycle, the exact byte path of a
        // warm restart.
        assertEquals(listOf(1, 2), leafRoundTrip(Int::class, mutableStateListOf(1, 2)))
        assertEquals(listOf(7L), leafRoundTrip(Long::class, mutableStateListOf(7L)))
        assertEquals(listOf(1.5f), leafRoundTrip(Float::class, mutableStateListOf(1.5f)))
        assertEquals(listOf(2.5), leafRoundTrip(Double::class, mutableStateListOf(2.5)))
        assertEquals(listOf(true), leafRoundTrip(Boolean::class, mutableStateListOf(true)))
        assertEquals(listOf('x'), leafRoundTrip(Char::class, mutableStateListOf('x')))
        assertEquals(listOf("hi"), leafRoundTrip(String::class, mutableStateListOf("hi")))
    }

    @Test fun theWitnessAdmitsTheINTERFACEElementKindsTheCodecREBUILDS() {
        // The design rests on `KClass.isInstance` answering correctly for interfaces on Kotlin/Native,
        // because the codec never returns the implementation class it was given: a nested `listOf()`
        // comes back an `ArrayList`, a `setOf()` a `LinkedHashSet`, a `mapOf()` a `LinkedHashMap`. If
        // an interface witness answered false, every nested-container slot would reset instead.
        assertEquals(listOf(listOf(1, 2)), leafRoundTrip(List::class, mutableStateListOf(listOf(1, 2))))
        assertEquals(listOf(setOf(1)), leafRoundTrip(Set::class, mutableStateListOf(setOf(1))))
        assertEquals(listOf(mapOf("a" to 1)), leafRoundTrip(Map::class, mutableStateListOf(mapOf("a" to 1))))
        // `MutableState<T>` is promotable as an element too, and the codec rebuilds it as a fresh
        // `SnapshotMutableStateImpl`: another interface witness, and one with no `equals`.
        val states = leafRoundTrip(MutableState::class, mutableStateListOf(mutableStateOf(41)))
        assertEquals(listOf(41), states?.map { it.value })
    }

    @Test fun theWitnessStillAdmitsAnEmptyAndAGoodPayload() {
        // The floor must not become a ceiling: no elements means nothing to disprove, so restore, empty.
        val listSaver = hotswanSnapshotStateListSaver<Int>(Int::class)
        val mapSaver = hotswanSnapshotStateMapSaver<String, Int>(String::class, Int::class)
        assertEquals(emptyList(), listSaver.restore(emptyList<Int>())?.toList())
        assertEquals(emptyMap(), mapSaver.restore(emptyMap<String, Int>())?.toMap())
        assertEquals(listOf(1, 2), listSaver.restore(listOf(1, 2))?.toList())
        assertEquals(mapOf("a" to 1), mapSaver.restore(mapOf("a" to 1))?.toMap())
    }

    @Test fun kClassIsInstanceHasTheSEMANTICSTheWitnessDependsOn() {
        // Kotlin/Native has no reflection, so this is the one runtime capability the whole witness
        // design rests on. Pinned here so a toolchain change that weakens it fails here, loudly, rather
        // than by silently resetting (or silently admitting) every promoted snapshot collection.
        assertTrue(Int::class.isInstance(1))
        assertFalse(Int::class.isInstance("a"))
        assertFalse(Int::class.isInstance(1L), "a widening read still CCEs — Long is NOT an Int")
        assertFalse(Int::class.isInstance(null), "null is skew for every witness the promoter emits")
        assertTrue(List::class.isInstance(ArrayList<Int>()), "interfaces must answer too")
    }

    /**
     * One full cross-world cycle for [live] through [saver]: register, `performSave`, codec encode,
     * codec decode, fresh registry, `consumeRestored`, `restore`. Returns the restored contents (a
     * plain `List`, so the assertion compares values rather than snapshot identities), or `null` when
     * the saver refused the payload.
     */
    private fun <T : Any> leafRoundTrip(witness: KClass<*>, live: SnapshotStateList<T>): List<T>? =
        roundTrip(hotswanSnapshotStateListSaver(witness), live)

    private fun <T> roundTrip(saver: Saver<SnapshotStateList<T>, Any>, live: SnapshotStateList<T>): List<T>? {
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        reg1.registerProvider("k") { with(saver) { scope.save(live) } }
        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!
        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        return saver.restore(reg2.consumeRestored("k")!!)?.toList()
    }
}
