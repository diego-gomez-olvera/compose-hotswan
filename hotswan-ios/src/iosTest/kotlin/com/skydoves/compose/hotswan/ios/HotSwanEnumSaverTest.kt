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
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.SaverScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for the plain-`enum` savers ([hotswanEnumSaver] / [hotswanEnumStateSaver]), the `Saver`s the
 * promote pass injects for a plain `remember { <E> }` / `remember { mutableStateOf(<E>) }`. Proves:
 * (1) `save` reduces the enum to its codec-encodable `name` `String`; (2) `restore` looks the constant back
 * up by name; (3) an unknown name (a renamed/removed constant across reloads) reduces to `null` (a graceful
 * whole reset, the floor); and (4) the full cross-world round-trip through [HotSwanStateCodec] +
 * [SaveableStateRegistry], the byte path a warm-restart reload of a promoted `enum` `remember` takes
 * (otherwise it fails as `MutableState<E> not encodable`).
 */
class HotSwanEnumSaverTest {

    // Stands in for an app's UI-mode enum held in a plain `remember`.
    private enum class Style { GRID, LIST, CAROUSEL }

    private val scope = SaverScope { true }

    // ── single value ──────────────────────────────────────────────────────────────
    @Test fun saverReducesToNameStringAndRestoresEqualValue() {
        val saver = hotswanEnumSaver(Style.values())
        val saved = with(saver) { scope.save(Style.CAROUSEL) }
        assertEquals("CAROUSEL", saved, "save must reduce the enum to its name String")
        assertTrue(HotSwanStateCodec.isEncodable(saved), "the reduced form must be codec-encodable (T_STRING)")

        assertEquals(Style.CAROUSEL, saver.restore(saved!!), "restore must rebuild the same constant")
    }

    @Test fun saverRoundTripsEveryConstant() {
        val saver = hotswanEnumSaver(Style.values())
        for (v in Style.values()) {
            assertEquals(v, saver.restore(with(saver) { scope.save(v) }!!))
        }
    }

    // ── MutableState<E> ─────────────────────────────────────────────────────────────
    @Test fun stateSaverReducesInnerAndRestoresFreshObservableState() {
        val saver = hotswanEnumStateSaver(Style.values())
        val saved = with(saver) { scope.save(mutableStateOf(Style.LIST)) }
        assertEquals("LIST", saved)

        val restored: MutableState<Style>? = saver.restore(saved!!)
        assertEquals(Style.LIST, restored!!.value)
        // A real, writable MutableState (not a frozen snapshot): the call-site type the promoter expects.
        restored.value = Style.GRID
        assertEquals(Style.GRID, restored.value)
    }

    // ── graceful floor (unknown name → null) ─────────────────────────────────────────
    @Test fun saverReturnsNullForUnknownName() {
        val saver = hotswanEnumSaver(Style.values())
        // A constant the old world persisted but this world no longer declares ⇒ null ⇒ init re-runs.
        assertNull(saver.restore("REMOVED_CONSTANT"))
    }

    @Test fun stateSaverReturnsNullForUnknownName() {
        val saver = hotswanEnumStateSaver(Style.values())
        // null (not a live mutableStateOf(null)) so a non-null-typed `enum.ordinal` read never SIGSEGVs.
        assertNull(saver.restore("REMOVED_CONSTANT"))
    }

    // ── full cross-world reload round-trip (registry + codec) ────────────────────────
    @Test fun fullReloadRoundTripPreservesEnum() {
        // World 1: exactly what a promoted `rememberSaveable(saver = hotswanEnumSaver())` registers.
        val saver = hotswanEnumSaver(Style.values())
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        reg1.registerProvider("e") { with(saver) { scope.save(Style.CAROUSEL) } }

        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!

        // World 2: a fresh registry seeded from the file; `consumeRestored` → `saver.restore`.
        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        val restored = saver.restore(reg2.consumeRestored("e")!!)
        assertEquals(Style.CAROUSEL, restored, "the enum must survive the whole codec+registry path")
    }

    @Test fun fullReloadRoundTripPreservesEnumMutableState() {
        val saver = hotswanEnumStateSaver(Style.values())
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        reg1.registerProvider("e") { with(saver) { scope.save(mutableStateOf(Style.LIST)) } }

        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!

        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        val restored = saver.restore(reg2.consumeRestored("e")!!)
        assertEquals(Style.LIST, restored!!.value)
    }

    // ── Set<enum> ────────────────────────────────────────────────────────────────────
    @Test fun setSaverReducesToNameListAndRestoresEqualSet() {
        val saver = hotswanEnumSetSaver(Style.values())
        val saved = with(saver) { scope.save(setOf(Style.CAROUSEL, Style.GRID)) }
        // Reduced to a List<String> of names (insertion order), the codec's T_LIST-of-T_STRING shape.
        assertEquals(listOf("CAROUSEL", "GRID"), saved, "save must reduce the set to a List<String> of names")
        assertTrue(HotSwanStateCodec.isEncodable(saved), "the reduced List<String> must be codec-encodable")
        assertEquals(setOf(Style.CAROUSEL, Style.GRID), saver.restore(saved!!), "restore must rebuild the set")
    }

    @Test fun setSaverRoundTripsEmptyAndFull() {
        val saver = hotswanEnumSetSaver(Style.values())
        // An empty set survives as empty (not dropped), e.g. an initial `emptySet<FilterType>()`.
        assertEquals(emptySet<Style>(), saver.restore(with(saver) { scope.save(emptySet()) }!!))
        val all = Style.values().toSet()
        assertEquals(all, saver.restore(with(saver) { scope.save(all) }!!))
    }

    @Test fun setSaverDropsUnknownNames() {
        // A constant renamed/removed across reloads is dropped from the rebuilt set; the valid subset
        // survives (graceful partial-degrade, unlike the whole single-value reset).
        val saver = hotswanEnumSetSaver(Style.values())
        assertEquals(setOf(Style.GRID), saver.restore(listOf("GRID", "REMOVED_CONSTANT")))
    }

    // ── MutableState<Set<enum>> ─────────────────────────────────────────────────────
    @Test fun setStateSaverReducesInnerAndRestoresFreshObservableState() {
        val saver = hotswanEnumSetStateSaver(Style.values())
        val saved = with(saver) { scope.save(mutableStateOf(setOf(Style.LIST, Style.GRID))) }
        assertEquals(listOf("LIST", "GRID"), saved)

        val restored: MutableState<Set<Style>>? = saver.restore(saved!!)
        assertEquals(setOf(Style.LIST, Style.GRID), restored!!.value)
        // A real, writable MutableState<Set<..>>: the call-site type the promoter expects.
        restored.value = setOf(Style.CAROUSEL)
        assertEquals(setOf(Style.CAROUSEL), restored.value)
    }

    // ── full cross-world reload round-trip (registry + codec) ────────────────────────
    @Test fun fullReloadRoundTripPreservesEnumSet() {
        val saver = hotswanEnumSetSaver(Style.values())
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        reg1.registerProvider("sel") { with(saver) { scope.save(setOf(Style.CAROUSEL, Style.LIST)) } }

        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!

        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        val restored = saver.restore(reg2.consumeRestored("sel")!!)
        assertEquals(setOf(Style.CAROUSEL, Style.LIST), restored, "the enum set must survive codec+registry")
    }

    @Test fun fullReloadRoundTripPreservesEnumSetMutableState() {
        val saver = hotswanEnumSetStateSaver(Style.values())
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        reg1.registerProvider("sel") {
            with(saver) { scope.save(mutableStateOf(setOf(Style.GRID, Style.CAROUSEL))) }
        }

        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!

        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        val restored = saver.restore(reg2.consumeRestored("sel")!!)
        assertEquals(setOf(Style.GRID, Style.CAROUSEL), restored!!.value)
    }
}
