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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for the pure (non-`@Composable`) core of [hotswanRemember] ([toSaveForm] and
 * [restoreOrInit]) plus a full cross-world reload round-trip (register, `performSave`,
 * [HotSwanStateCodec] encode/decode, new [SaveableStateRegistry], `restoreOrInit`). This is the
 * byte path a warm-restart reload takes, exercised without a live composition, so the ceiling
 * (serializable plain-remember survives) and the floor (non-serializable does not) are pinned by a
 * fast test.
 */
class HotSwanRememberTest {

    // ── toSaveForm ────────────────────────────────────────────────────────────
    @Test fun toSaveFormUnwrapsMutableStateInner() {
        assertEquals(42, toSaveForm(mutableStateOf(42)))
    }

    @Test fun toSaveFormCopiesSnapshotListToPlainList() {
        val form = toSaveForm(mutableStateListOf(10, 20, 30))
        assertEquals(listOf(10, 20, 30), form)
        assertTrue(form is List<*>)
    }

    @Test fun toSaveFormPassesPrimitiveThrough() {
        assertEquals(7, toSaveForm(7))
        assertEquals("hi", toSaveForm("hi"))
    }

    // ── restoreOrInit ─────────────────────────────────────────────────────────
    @Test fun restoreOrInitFallsBackToInitWhenNullRegistry() {
        assertEquals(99, restoreOrInit(null, "x") { 99 })
    }

    @Test fun restoreOrInitFallsBackToInitWhenAbsent() {
        val reg = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        assertEquals(99, restoreOrInit(reg, "x") { mutableStateOf(99) }.value)
    }

    @Test fun restoreOrInitSeedsMutableStateFromRestore() {
        val reg = SaveableStateRegistry(restoredValues = mapOf("b" to listOf(42)), canBeSaved = { true })
        assertEquals(42, restoreOrInit(reg, "b") { mutableStateOf(0) }.value)
    }

    @Test fun restoreOrInitRefillsSnapshotListFromRestore() {
        val reg = SaveableStateRegistry(
            restoredValues = mapOf("c" to listOf(listOf(10, 20, 30))),
            canBeSaved = { true },
        )
        val restored = restoreOrInit(reg, "c") { mutableStateListOf<Int>() }
        assertEquals(listOf(10, 20, 30), restored.toList())
    }

    // ── Full cross-world reload round-trip ─────────────────────────────────────
    @Test fun fullReloadRoundTripPreservesSerializableRememberState() {
        // World 1: the values plain `remember` produced, climbed past their init defaults.
        val b1 = mutableStateOf(0).apply { value = 127 }          // hotswanRemember("b") { mutableStateOf(0) }
        val c1 = mutableStateListOf(1, 2, 3, 4)                    // hotswanRemember("c") { mutableStateListOf() }
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        reg1.registerProvider("b") { toSaveForm(b1) }
        reg1.registerProvider("c") { toSaveForm(c1) }

        // …persisted exactly as HotSwanReloadableRoot's save loop does it.
        val bytes = HotSwanStateCodec.encode(reg1.performSave())
        val decoded = HotSwanStateCodec.decode(bytes)!!

        // World 2: a fresh registry seeded from the file; plain-remember slots restore.
        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        assertEquals(127, restoreOrInit(reg2, "b") { mutableStateOf(0) }.value)
        assertEquals(listOf(1, 2, 3, 4), restoreOrInit(reg2, "c") { mutableStateListOf<Int>() }.toList())
    }

    // ── The floor ──────────────────────────────────────────────────────────────
    @Test fun nonSerializableSaveFormIsRejectedByEncodableGate() {
        // A live, non-`@Serializable` holder: hotswanRemember must not register it (so it resets), and
        // must never hand the codec garbage. This is the unmovable floor (process-death parity).
        class LiveHandle(@Suppress("unused") val opaque: Any = Any())
        assertFalse(HotSwanStateCodec.isEncodable(toSaveForm(LiveHandle())))
    }

    @Test fun nonSerializableStateResetsAcrossReload() {
        // Register only the encodable "b"; the non-encodable "e" is (correctly) not registered by
        // hotswanRemember, so after a round-trip it is absent and restoreOrInit runs init(), a reset.
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        reg1.registerProvider("b") { toSaveForm(mutableStateOf(5)) }
        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!
        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        // "e" was never saved: cold init (0), i.e. reset.
        assertEquals(0, restoreOrInit(reg2, "e") { mutableStateOf(0) }.value)
        // "b" still survives alongside it.
        assertEquals(5, restoreOrInit(reg2, "b") { mutableStateOf(0) }.value)
    }

    // ── The type-skew floor ───────────────────────────────────────────────────────────────────────
    //
    // Every cast in [restoreOrInit] is unchecked (`T` is erased; `MutableState<*>` -> `MutableState<Any?>`
    // is free), so without a type check a wrongly-typed payload would be planted, and the
    // `ClassCastException` would fire in the caller's frame on the first typed read after the swap, the
    // first frame of the reloaded UI. Reachable with no corruption at all: edit `remember { 0 }` to
    // `remember { "" }` and the previous world's file still holds an Int under the same key.

    @Test fun restoreOrInitResetsALeafWhoseSavedTypeNoLongerMatches() {
        val reg = SaveableStateRegistry(restoredValues = mapOf("k" to listOf("was a String")), canBeSaved = { true })
        // Without the guard this would return the String, and this line (the caller's cast) would throw.
        assertEquals(7, restoreOrInit(reg, "k") { 7 })
    }

    @Test fun restoreOrInitResetsAMutableStateWhoseSavedTypeNoLongerMatches() {
        val reg = SaveableStateRegistry(restoredValues = mapOf("b" to listOf("was a String")), canBeSaved = { true })
        // Without the guard the fresh state would hold a String and `.value` would throw at the call site.
        assertEquals(0, restoreOrInit(reg, "b") { mutableStateOf(0) }.value)
    }

    @Test fun restoreOrInitStillAcceptsAContainerWhoseIMPLEMENTATIONClassDiffers() {
        // `emptyList()` is not an `ArrayList`, and the codec decodes every list back as one. Comparing
        // runtime classes naively here would silently reset a whole family of real, correct restores.
        val reg = SaveableStateRegistry(
            restoredValues = mapOf("l" to listOf(ArrayList(listOf(1, 2)))),
            canBeSaved = { true },
        )
        assertEquals(listOf(1, 2), restoreOrInit(reg, "l") { mutableStateOf(emptyList<Int>()) }.value)
    }

    @Test fun isRestoreCompatibleRefusesOnlyWhatItCanProveWrong() {
        assertTrue(isRestoreCompatible(1, 2), "same leaf type")
        assertTrue(isRestoreCompatible(emptyList<Int>(), ArrayList(listOf(1))), "any List for any List")
        assertTrue(isRestoreCompatible(emptyMap<String, Int>(), LinkedHashMap<String, Int>()), "any Map for any Map")
        assertTrue(isRestoreCompatible(emptySet<Int>(), LinkedHashSet<Int>()), "any Set for any Set")
        assertFalse(isRestoreCompatible(1, "s"), "Int slot, String payload")
        assertFalse(isRestoreCompatible(1, 1L), "Int slot, Long payload — a widening read still CCEs")
        assertFalse(isRestoreCompatible(1, null), "a null into a non-null-typed read is the crash itself")
        // The known residual: `mutableStateOf<T?>(null)` carries no type to compare against, and
        // refusing there would break the single most common nullable-state idiom's restore outright.
        assertTrue(isRestoreCompatible(null, "anything"), "a null template cannot be checked")
    }

    // ── Element-level type skew ───────────────────────────────────────────────────────────────────
    //
    // Checking only the container shape ("any List for any List") leaves the same erasure hole the
    // snapshot savers had: the shape says nothing about what the caller reads out of it. A
    // `remember { mutableStateListOf(1, 2, 3) }` edited to hold Strings would get the previous world's
    // Ints poured into it, and the `ClassCastException` would fire on the caller's first typed read. The
    // check recurses into the container and compares each restored element against the elements
    // `init()` itself produced.

    @Test fun restoreOrInitResetsAListWhoseELEMENTTypeNoLongerMatches() {
        val reg = SaveableStateRegistry(
            restoredValues = mapOf("c" to listOf(listOf("a", "b"))),
            canBeSaved = { true },
        )
        val restored = restoreOrInit(reg, "c") { mutableStateListOf(1, 2, 3) }
        assertEquals(listOf(1, 2, 3), restored.toList(), "a List<String> payload must reset the slot")
        assertEquals(6, restored.sumOf { it }) // ← the typed read an unchecked element would crash
    }

    @Test fun restoreOrInitKeepsTheInitContentsWhenThePayloadIsNotEvenAList() {
        // The payload must be checked before the template is cleared: otherwise a refused restore would
        // leave the caller with an empty list rather than the `init()` contents, a silent, avoidable data
        // loss on top of the reset.
        val reg = SaveableStateRegistry(restoredValues = mapOf("c" to listOf("nope")), canBeSaved = { true })
        assertEquals(listOf(1, 2, 3), restoreOrInit(reg, "c") { mutableStateListOf(1, 2, 3) }.toList())
    }

    @Test fun restoreOrInitStillRefillsAListWhoseElementsSTILLMatch() {
        val reg = SaveableStateRegistry(restoredValues = mapOf("c" to listOf(listOf(7, 8))), canBeSaved = { true })
        assertEquals(listOf(7, 8), restoreOrInit(reg, "c") { mutableStateListOf(1) }.toList())
    }

    @Test fun restoreOrInitRefillsASnapshotMapInsteadOfPlantingAPlainOne() {
        // A map template must not fall through to the leaf arm, which would return the decoded
        // `LinkedHashMap` itself. The call site reads it as `SnapshotStateMap`, so that would be a
        // container-shape CCE on the first frame.
        val reg = SaveableStateRegistry(
            restoredValues = mapOf("m" to listOf(mapOf("b" to 2))),
            canBeSaved = { true },
        )
        // A wrong return type would throw on this line: the call site's own checked cast of the returned
        // `T`. (That is also why the `is` assertion below is statically redundant: the compiler knows
        // the declared type; only the runtime could disagree.)
        val restored = restoreOrInit(reg, "m") { mutableStateMapOf("a" to 1) }
        @Suppress("USELESS_IS_CHECK")
        assertTrue(restored is SnapshotStateMap<*, *>, "must be the fresh OBSERVABLE map, not the payload")
        assertEquals(mapOf("b" to 2), restored.toMap())
    }

    @Test fun restoreOrInitResetsAMapWhoseKEYTypeNoLongerMatches() {
        val reg = SaveableStateRegistry(
            restoredValues = mapOf("m" to listOf(mapOf(1 to 2))),
            canBeSaved = { true },
        )
        val restored = restoreOrInit(reg, "m") { mutableStateMapOf("a" to 1) }
        assertEquals(mapOf("a" to 1), restored.toMap(), "a Map<Int, Int> payload must reset the slot")
        assertEquals(1, restored.keys.sumOf { it.length }) // ← the typed key read
    }

    @Test fun isRestoreCompatibleChecksELEMENTSNotJustTheContainer() {
        assertFalse(isRestoreCompatible(listOf(1), listOf("a")), "Int list slot, String list payload")
        assertTrue(isRestoreCompatible(listOf(1), listOf(2, 3)), "same element type, different values")
        assertFalse(isRestoreCompatible(mapOf("a" to 1), mapOf(1 to "a")), "keys AND values are read typed")
        assertTrue(isRestoreCompatible(mapOf("a" to 1), mapOf("b" to 2)))
        assertFalse(isRestoreCompatible(setOf(1), setOf("a")))
        // A heterogeneous template admits every element kind it itself contains; refusing there would
        // reset a perfectly good `listOf(1, "a")` restore.
        assertTrue(isRestoreCompatible(listOf(1, "a"), listOf("b", 2)))
        // Recursing through the container arms gives the nested element check for free.
        assertFalse(isRestoreCompatible(listOf(listOf(1)), listOf(listOf("a"))))
        assertTrue(isRestoreCompatible(listOf(listOf(1)), listOf(listOf(2, 3))))
        // The known residual: an empty template carries no element type, and refusing there would
        // break the `mutableStateListOf<T>()` idiom, the single most common shape of all.
        assertTrue(isRestoreCompatible(emptyList<Int>(), listOf("anything")), "an empty template cannot be checked")
    }

    @Test fun restoreOrInitNeverThrowsEvenForAHostileTemplate() {
        // The outer belt: whatever a consumer's `init()` produced, this answers a usable value.
        class Weird : MutableList<Any?> by ArrayList() {
            override fun addAll(elements: Collection<Any?>): Boolean = throw IllegalStateException("hostile")
        }
        val reg = SaveableStateRegistry(restoredValues = mapOf("w" to listOf(listOf(1, 2))), canBeSaved = { true })
        assertNotNull(restoreOrInit(reg, "w") { Weird() })
    }
}
