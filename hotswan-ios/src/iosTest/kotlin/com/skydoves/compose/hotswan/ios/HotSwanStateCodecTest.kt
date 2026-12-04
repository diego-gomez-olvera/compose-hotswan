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
import platform.Foundation.NSTemporaryDirectory
import kotlin.test.BeforeTest
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.skydoves.compose.hotswan.reload.IosReloadHealthHandler
import com.skydoves.compose.hotswan.reload.IosReloadHealthRecorder

/**
 * Round-trip tests for [HotSwanStateCodec], the KN serializer for Compose's `performSave()` shape
 * `Map<String, List<Any?>>`. Mirrors what flows through it on the reload-survival path: primitive
 * `rememberSaveable` (a `MutableState`), `LazyListState` (`[index, offset]`), nested lists/maps, and the
 * documented lossy fallback for non-serializable values.
 */
class HotSwanStateCodecTest {

    /**
     * The drop tally is a process singleton (one KN world = one dev session), and every test class in this
     * binary shares it. Any assertion about what a drop reported has to start from empty or it is asserting
     * on whatever ran before it.
     */
    @BeforeTest
    fun resetDropTally() {
        HotSwanStateCodec.resetDropStats()
    }

    private fun roundTrip(map: Map<String, List<Any?>>): Map<String, List<Any?>> {
        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(map))
        assertNotNull(decoded, "decode returned null")
        return decoded
    }

    @Test
    fun primitivesRoundTrip() {
        val decoded = roundTrip(
            mapOf("k" to listOf(true, 42, 9_000_000_000L, 3.5f, 2.5, "héllo ✦", null)),
        )
        val v = decoded.getValue("k")
        assertEquals(true, v[0])
        assertEquals(42, v[1])
        assertEquals(9_000_000_000L, v[2])
        assertEquals(3.5f, v[3])
        assertEquals(2.5, v[4])
        assertEquals("héllo ✦", v[5])
        assertNull(v[6])
    }

    @Test
    fun nestedListAndMapRoundTrip() {
        val decoded = roundTrip(
            mapOf("scroll" to listOf(listOf(85, 0), mapOf("a" to 1, "b" to listOf(2, 3)))),
        )
        val v = decoded.getValue("scroll")
        assertEquals(listOf(85, 0), v[0])
        assertEquals(mapOf("a" to 1, "b" to listOf(2, 3)), v[1])
    }

    @Test
    fun mutableStateRoundTripsAsReconstructedState() {
        // `rememberSaveable { mutableStateOf(7) }` registers the raw MutableState; it must survive as
        // a MutableState carrying the same value (the reload's holder reads `.value`).
        val decoded = roundTrip(mapOf("n" to listOf(mutableStateOf(7))))
        val restored = decoded.getValue("n")[0]
        assertTrue(restored is MutableState<*>, "expected a reconstructed MutableState, got $restored")
        assertEquals(7, restored.value)
    }

    @Test
    fun nonSerializableValueIsDroppedNotThrown() {
        // Lenient canBeSaved lets internal/non-serializable values reach the codec; they must be
        // dropped to null (documented lossy) rather than crash.
        val decoded = roundTrip(mapOf("x" to listOf(Any(), 5)))
        val v = decoded.getValue("x")
        assertNull(v[0], "non-serializable Any should decode to null")
        assertEquals(5, v[1])
    }

    private enum class HeaderState { Title, Search }

    @Test
    fun mutableStateWrappingNonEncodableInnerBecomesBareNull_notLiveNullState() {
        // `rememberSaveable { mutableStateOf(enum) }`: Compose's mutableStateSaver yields a MutableState
        // wrapping the (non-encodable) enum. Restoring it as a live `mutableStateOf(null)` would make the
        // app's `enum.ordinal` SIGSEGV. It must instead decode to a bare null so rememberSaveable falls back
        // to its init() default, while sibling positional slots (scroll, primitives, consumed by index) are
        // preserved unshifted.
        val decoded = roundTrip(
            mapOf(
                "scheduleScope" to listOf(
                    mutableStateOf(false),              // 0 bookmarkFilter
                    mutableStateOf(""),                 // 1 searchQuery
                    listOf(7, 226),                     // 2 scroll [index, offset]
                    mutableStateOf(HeaderState.Title),  // 3 headerState: non-encodable enum inner
                    false,                              // 4 isSearch (raw Boolean)
                    mutableStateOf(false),              // 5 firstScrollPerformed
                ),
            ),
        )
        val v = decoded.getValue("scheduleScope")
        assertEquals(6, v.size, "positional slots must not shift")
        assertEquals(false, (v[0] as MutableState<*>).value)
        assertEquals("", (v[1] as MutableState<*>).value)
        assertEquals(listOf(7, 226), v[2], "scroll must survive alongside the dropped enum state")
        assertNull(v[3], "non-encodable MutableState<enum> must decode to a bare null")
        assertTrue(v[3] !is MutableState<*>, "must NOT be a live MutableState(null) — that crashes on enum.ordinal")
        assertEquals(false, v[4])
        assertEquals(false, (v[5] as MutableState<*>).value)
    }

    @Test
    fun mutableStateOfEncodableListStillRoundTrips() {
        // Guard: encodable-inner states (e.g. a MutableState holding a List) still round-trip.
        val decoded = roundTrip(mapOf("k" to listOf(mutableStateOf(listOf(1, 2, 3)))))
        assertEquals(listOf(1, 2, 3), (decoded.getValue("k")[0] as MutableState<*>).value)
    }

    // ── map keys that cannot be round-tripped ──────────────────────────────────────────────────
    //
    // Two structurally different maps reach the codec, and they need different rules: a save form is
    // whole-dropped, a holder map stays entry-wise, and both report the loss.

    @Test
    fun userSaverMapWithAnUnencodableKeyWholeDrops_ratherThanRestoringAHalfMap() {
        // A user `Saver`'s save form (values are plain values, not save-containers). Its entries are the
        // fields of one value, so handing `restore` a map with entries missing rebuilds a half-populated
        // object: a silent wrong-value restore, which the whole-drop discipline everywhere else in this
        // codec exists to prevent (see the MutableState/SavedState/List/Set arms). It must whole-drop to a
        // bare null so `rememberSaveable` falls back to `init()` instead.
        val decoded = roundTrip(mapOf("m" to listOf(mapOf(1 to "a", Any() to "b", "s" to "c"), 42)))
        val v = decoded.getValue("m")
        assertEquals(2, v.size, "positional slots must not shift")
        assertNull(v[0], "a save-form map with an unencodable KEY must whole-drop, not restore a half map")
        assertEquals(42, v[1], "an encodable sibling positional slot still survives")
    }

    @Test
    fun holderShapedMapWithAnExoticDestinationKeyKeepsTheOtherDestinations() {
        // The other shape: a `SaveableStateHolder`'s `destinationKey -> registrySaveMap` (values are Maps),
        // whose entries are independent save scopes. A nav route object / lazy-layout `DefaultLazyKey`
        // destination cannot be rebuilt, but whole-dropping here would cost every destination its state
        // because one of them was keyed by an object. So this shape stays entry-wise, like the positional
        // provider slots.
        val decoded = roundTrip(
            mapOf(
                "holderKey" to listOf(
                    mapOf(
                        "ScheduleScreen" to mapOf("k" to listOf(mutableStateOf(7))),
                        Any() to mapOf("k" to listOf(mutableStateOf(9))),
                    ),
                ),
            ),
        )
        @Suppress("UNCHECKED_CAST")
        val holder = decoded.getValue("holderKey")[0] as Map<Any?, Any?>
        assertEquals(1, holder.size, "the object-keyed destination is dropped, the rest are kept")
        @Suppress("UNCHECKED_CAST")
        val scope = holder["ScheduleScreen"] as Map<Any?, Any?>
        @Suppress("UNCHECKED_CAST")
        val slot = scope["k"] as List<Any?>
        assertEquals(7, (slot[0] as MutableState<*>).value, "the surviving destination keeps its state")
    }

    @Test
    fun everyMapKeyDropIsRECORDED_notSilent() {
        // Both branches must call `noteDrop`: a partial loss that reports nothing leaves a developer whose
        // state came back half-filled with no line anywhere telling them why.
        HotSwanStateCodec.encode(mapOf("form" to listOf(mapOf(1 to "a", Any() to "b"))))
        val formDrop = assertNotNull(HotSwanStateCodec.dropSummary(), "the whole-drop must be recorded")
        assertTrue("form" in formDrop, "the drop must name the slot it happened at, got: $formDrop")
        assertTrue("KEY" in formDrop, "the drop must say the KEY was the problem, got: $formDrop")

        HotSwanStateCodec.resetDropStats()
        HotSwanStateCodec.encode(
            mapOf("holder" to listOf(mapOf("keep" to mapOf("k" to listOf(1)), Any() to mapOf("k" to listOf(2))))),
        )
        val scopeDrop = assertNotNull(
            HotSwanStateCodec.dropSummary(),
            "the entry-wise scope drop must be recorded too — it is still state the user loses",
        )
        assertTrue("holder" in scopeDrop, "the drop must name the slot it happened at, got: $scopeDrop")
    }

    @Test
    fun aFullyLeafKeyedMapIsNeverDroppedAndNeverReported() {
        // Guard both directions: the ordinary case must be untouched by the split and must not add a phantom
        // drop line (a diagnostic that fires when nothing was lost is worse than none).
        val decoded = roundTrip(mapOf("m" to listOf(mapOf(1 to "a", "s" to "c", 2L to listOf(3, 4)))))
        @Suppress("UNCHECKED_CAST")
        val inner = decoded.getValue("m")[0] as Map<Any?, Any?>
        assertEquals(3, inner.size)
        assertEquals("a", inner[1])
        assertEquals("c", inner["s"])
        assertEquals(listOf(3, 4), inner[2L])
        assertNull(HotSwanStateCodec.dropSummary(), "nothing was lost, so nothing may be reported")
    }

    @Test
    fun savedStateWithPrimitivesNestedAndListRoundTrips() {
        // `rememberSerializable` (nav3 backstack) reduces state to an `androidx.savedstate.SavedState`. It
        // must survive as a real, deeply-equal SavedState so the app's `decodeFromSavedState` reads it back
        // and nav restores. Contents mirror what the `SavedStateEncoder` emits: primitives,
        // `List<Int>`/`List<String>`, and an index-keyed nested SavedState (how it encodes a structured
        // element such as a backstack entry).
        val original = savedState {
            putInt("i", 42)
            putString("route", "session/detail")
            putBoolean("bookmarked", true)
            putIntList("ints", listOf(1, 2, 3))
            putStringList("strs", listOf("a", "b"))
            putSavedState(
                "0",
                savedState {
                    putString("type", "SessionDetail")
                    putInt("sessionId", 7)
                },
            )
        }
        val decoded = roundTrip(mapOf("nav" to listOf(original)))
        val restored = decoded.getValue("nav")[0]
        assertTrue(restored is SavedState, "expected a reconstructed SavedState, got $restored")
        // Deep structural equality over the whole tree (primitives + lists + nested SavedState).
        assertTrue(
            restored.read { contentDeepEquals(original) },
            "decoded SavedState must be content-deep-equal to the original",
        )
        // Spot-check typed reads work (they cast on the exact stored runtime types).
        assertEquals(42, restored.read { getInt("i") })
        assertEquals("session/detail", restored.read { getString("route") })
        assertEquals(listOf(1, 2, 3), restored.read { getIntList("ints") })
        assertEquals("SessionDetail", restored.read { getSavedState("0") }.read { getString("type") })
    }

    @Test
    fun savedStateTypedArraysAndCharRoundTripWithExactTypes() {
        // Typed arrays must keep their exact runtime type (the reader casts `map[key] as? IntArray`);
        // a generic list decode would fail the cast and crash restore. Also covers Char.
        val original = savedState {
            putIntArray("ia", intArrayOf(1, 2, 3))
            putLongArray("la", longArrayOf(9_000_000_000L, -1L))
            putFloatArray("fa", floatArrayOf(1.5f, 2.5f))
            putDoubleArray("da", doubleArrayOf(1.25, 2.5))
            putBooleanArray("za", booleanArrayOf(true, false, true))
            putCharArray("ca", charArrayOf('h', 'i'))
            putStringArray("sa", arrayOf("x", "y"))
            putChar("c", 'Z')
        }
        val decoded = roundTrip(mapOf("k" to listOf(original)))
        val restored = decoded.getValue("k")[0] as SavedState
        assertTrue(
            restored.read { contentDeepEquals(original) },
            "decoded SavedState (arrays + char) must be content-deep-equal",
        )
        // Typed getters succeed only if the exact array runtime types were preserved.
        assertEquals(listOf(1, 2, 3), restored.read { getIntArray("ia") }.toList())
        assertEquals(listOf("x", "y"), restored.read { getStringArray("sa") }.toList())
        assertEquals('Z', restored.read { getChar("c") })
    }

    @Test
    fun savedStateInsideMutableStateRoundTrips() {
        // Guard the interaction with the MutableState path: a MutableState wrapping a (fully-encodable)
        // SavedState must survive as a live MutableState carrying an equal SavedState.
        val ss = savedState { putInt("x", 5) }
        val decoded = roundTrip(mapOf("k" to listOf(mutableStateOf(ss))))
        val restored = decoded.getValue("k")[0]
        assertTrue(restored is MutableState<*>)
        assertTrue((restored.value as SavedState).read { contentDeepEquals(ss) })
    }

    @Test
    fun oldVersion1HeaderStillDecodes() {
        // Version-1 files are a strict subset; the decoder must still accept a version-1 header so state
        // written by an older runtime survives the first reload after upgrade.
        val bytes = HotSwanStateCodec.encode(mapOf("n" to listOf(mutableStateOf(7), listOf(85, 0))))
        bytes[2] = 1 // force the version byte back to 1 (content uses only version-1 tags)
        val decoded = HotSwanStateCodec.decode(bytes)
        assertNotNull(decoded, "a version-1 header must still decode")
        assertEquals(7, (decoded.getValue("n")[0] as MutableState<*>).value)
        assertEquals(listOf(85, 0), decoded.getValue("n")[1])
    }

    @Test
    fun unknownFutureVersionHeaderRejected() {
        val bytes = HotSwanStateCodec.encode(mapOf("k" to listOf(1)))
        bytes[2] = 99
        assertNull(HotSwanStateCodec.decode(bytes), "an unknown future version must decode to null (fresh start)")
    }

    @Test
    fun fileRoundTrip() {
        val path = NSTemporaryDirectory().trimEnd('/') + "/hotswan_state_codectest.bin"
        val map = mapOf("n" to listOf(mutableStateOf(123)), "scroll" to listOf(listOf(85, 0)))
        assertTrue(HotSwanStateCodec.writeToFile(path, map), "writeToFile failed")
        val back = HotSwanStateCodec.readFromFile(path)
        assertNotNull(back, "readFromFile returned null")
        assertEquals(123, (back.getValue("n")[0] as MutableState<*>).value)
        assertEquals(listOf(85, 0), back.getValue("scroll")[0])
    }

    @Test
    fun garbageBytesDecodeToNull() {
        assertNull(HotSwanStateCodec.decode(byteArrayOf(1, 2, 3)))
        assertNull(HotSwanStateCodec.decode(ByteArray(0)))
    }

    @Test
    fun emptyMapRoundTrips() {
        assertEquals(emptyMap(), roundTrip(emptyMap()))
    }

    /** A non-encodable domain object, like a navigation stack's `Page` backstack element. */
    private class FakePage(@Suppress("unused") val idx: Int)

    @Test
    fun navBackstackListSaverFormWholeDropsToNull_notListOfNulls() {
        // A nav `rememberSaveable(saver = listSaver{ save = { it.stack } })` reduces the backstack to a
        // `List<Page>` of domain objects. The codec cannot encode `Page`; a per-element null-fill would
        // decode to `[null]`, so the app's `listSaver.restore` would rebuild a `NavigationStack(null)` whose
        // first typed read renders nothing: a blank screen after a warm-restart reload. The nested
        // non-encodable list must instead whole-drop to a bare null so `consumeRestored` yields null and
        // `rememberSaveable` falls back to `init` (nav resets to its root screen), mirroring the
        // MutableState/SavedState drop.
        val decoded = roundTrip(mapOf("nav" to listOf(listOf(FakePage(0), FakePage(1)))))
        val v = decoded.getValue("nav")
        assertEquals(1, v.size, "positional slot count preserved")
        assertNull(v[0], "a nested list with non-encodable elements must decode to a bare null, not a list of nulls")
    }

    @Test
    fun navBackstackWholeDrop_isReportedWithItsSlotPathAndElementType() {
        // The backstack whole-drop above is correct (a `List<null>` would blank the screen), but it must be
        // reported with the slot and the element type, not as an anonymous "List has a non-encodable
        // element" sentence that reads the same for a nav backstack and a throwaway internal value.
        HotSwanStateCodec.encode(
            mapOf(
                "navKey" to listOf(listOf(FakePage(0), FakePage(1))),
                "scrollKey" to listOf(listOf(3, 12)),
            ),
        )
        val summary = assertNotNull(HotSwanStateCodec.dropSummary(), "the backstack drop must be recorded")
        assertTrue("navKey" in summary, "the report must name the SLOT that was lost, got: $summary")
        assertTrue("FakePage" in summary, "the report must name the element TYPE, got: $summary")
        assertTrue(
            "start destination" in summary,
            "the report must say what the user will SEE (back at the start destination), got: $summary",
        )
        assertFalse("scrollKey" in summary, "an encodable sibling slot must not appear in the report")
    }

    @Test
    fun aListSaverBackstackReallyDoesSendTheUserBackToTheStartDestination() {
        // End to end through the real `SaveableStateRegistry` and a real `listSaver` rather than the codec
        // alone: the difference between "the codec emitted a null" and "the user lost their place".
        // Unaffected by `key(ROOT_ANCHOR)`: the anchor fixes positional-key drift (the slot is still asked
        // for under the same key), while this loss is an encodability one (the key is found, its value is
        // gone).
        //
        // No safe encoding extension is in reach for this shape: restoring the slot means reconstructing
        // `FakePage` instances on the other side of a process-image swap, which needs either a `KSerializer`
        // (compile-time, and the user supplied an explicit `Saver`, so `RememberSaveablePromoter` must not
        // substitute its own save contract) or runtime reflection (Kotlin/Native has none). What can be fixed
        // is the silence, which is what the reporting above does.
        val backstack = listOf(FakePage(0), FakePage(1), FakePage(2))
        val saver = androidx.compose.runtime.saveable.listSaver<List<FakePage>, FakePage>(
            save = { it },
            restore = { it },
        )
        val outgoing = androidx.compose.runtime.saveable.SaveableStateRegistry(
            restoredValues = null,
            canBeSaved = { HotSwanStateCodec.canBeSaved(it) },
        )
        val scope = androidx.compose.runtime.saveable.SaverScope { outgoing.canBeSaved(it) }
        outgoing.registerProvider("nav") { with(saver) { scope.save(backstack) } }

        // …the warm restart: encode what the outgoing world saved, decode it in the incoming one.
        val incoming = androidx.compose.runtime.saveable.SaveableStateRegistry(
            restoredValues = HotSwanStateCodec.decode(HotSwanStateCodec.encode(outgoing.performSave())),
            canBeSaved = { HotSwanStateCodec.canBeSaved(it) },
        )
        val consumed = incoming.consumeRestored("nav")
        assertNull(
            consumed,
            "the backstack slot must come back EMPTY (never a List of nulls, which would rebuild a " +
                "backstack of nulls and blank the screen)",
        )
        // Which is what makes `rememberSaveable` run its `init`, i.e. the start destination.
        val restoredStack = consumed?.let { saver.restore(it) } ?: listOf(FakePage(0))
        assertEquals(1, restoredStack.size, "the user is back on the start destination after the reload")

        // …and that is reported, with the slot key and the element type.
        val summary = assertNotNull(HotSwanStateCodec.dropSummary())
        assertTrue("nav" in summary && "FakePage" in summary, "the loss must be explained, got: $summary")
    }

    @Test
    fun aDropDeepInsideAHolderIsAttributedToItsFullSlotPath() {
        // The nav-app shape: the lost slot is two scopes deep inside a `SaveableStateHolder`. A drop line
        // that named only the type would leave a developer with no way to find which screen reset.
        HotSwanStateCodec.encode(
            mapOf(
                "holderKey" to listOf(
                    mapOf("DetailScreen" to mapOf("navKey" to listOf(listOf(FakePage(0))))),
                ),
            ),
        )
        val summary = assertNotNull(HotSwanStateCodec.dropSummary())
        assertTrue(
            "holderKey" in summary && "DetailScreen" in summary && "navKey" in summary,
            "the drop path must walk holder -> destination -> slot, got: $summary",
        )
    }

    @Test
    fun theSameSlotDroppingOnEveryTickStaysONEReportedDrop() {
        // The tally is deduplicated: the save loop encodes ~3×/s for the whole session, so a permanently
        // unencodable slot is re-dropped on every tick. Adding the slot path to the dedup key must not change
        // that: a path is a static property of the save tree, so the same slot stays one entry no matter how
        // many ticks run.
        repeat(50) { HotSwanStateCodec.encode(mapOf("navKey" to listOf(listOf(FakePage(0))))) }
        assertEquals(
            1,
            HotSwanStateCodec.dropKindCount(),
            "50 encodes of the same unencodable slot must be ONE reported drop kind",
        )
        // …while two different slots losing state are genuinely two different facts.
        HotSwanStateCodec.encode(
            mapOf("navKey" to listOf(listOf(FakePage(0))), "otherKey" to listOf(listOf(FakePage(1)))),
        )
        assertEquals(2, HotSwanStateCodec.dropKindCount(), "a second lossy slot is a second fact")
    }

    @Test
    fun nestedNonEncodableListDrop_preservesEncodableSiblingSlot() {
        // The whole-drop is per nested value: an encodable sibling positional slot (e.g. a scroll
        // primitive saved under the same key) still survives unshifted alongside the dropped nav list.
        val decoded = roundTrip(mapOf("k" to listOf(42, listOf(FakePage(0)))))
        val v = decoded.getValue("k")
        assertEquals(2, v.size, "positional slots must not shift")
        assertEquals(42, v[0], "encodable sibling positional slot must survive")
        assertNull(v[1], "the non-encodable nested list slot is dropped to null")
    }

    @Test
    fun fullyEncodableNestedListStillRoundTrips() {
        // Guard: the whole-drop must not affect a nested list whose elements are all encodable:
        // LazyListState `[index, offset]`, and `List<Int>`/`List<String>` (putIntList/putStringList).
        val decoded = roundTrip(mapOf("k" to listOf(listOf(85, 0), listOf("a", "b"))))
        val v = decoded.getValue("k")
        assertEquals(listOf(85, 0), v[0])
        assertEquals(listOf("a", "b"), v[1])
    }

    @Test
    fun navNestedMultiProviderSlot_scrollSurvivesNonEncodableSibling() {
        // The nav-app scroll case. A nav `SaveableStateHolder` stores each destination's
        // `SaveableStateRegistry.performSave()` map nested under a holder key:
        //   holderKey -> [ { "ScheduleScreen" -> { collidedKey -> [multi-provider slot], … } } ]
        // Six `rememberSaveable`s sharing one positional key make `collidedKey`'s value a 6-element
        // multi-provider slot with an encodable `LazyListState` scroll `[index, offset]` alongside a
        // non-encodable `MutableState<enum>` (headerState). The slot lives at depth ≥ 2 (inside the holder's
        // registry map); a whole-`List` drop there would reset scroll and every sibling on every warm-restart
        // reload. A registry map's provider-slot values stay element-wise at any depth: scroll survives, only
        // the enum position becomes null.
        val decoded = roundTrip(
            mapOf(
                "holderKey" to listOf(
                    mapOf(
                        "ScheduleScreen" to mapOf(
                            "collidedKey" to listOf(
                                mutableStateOf(false),              // 0 bookmarkFilter
                                mutableStateOf(""),                 // 1 searchQuery
                                listOf(7, 226),                     // 2 scroll [index, offset]
                                mutableStateOf(HeaderState.Title),  // 3 headerState: non-encodable enum
                                false,                              // 4 isSearch (raw Boolean)
                                mutableStateOf(false),              // 5 firstScrollPerformed
                            ),
                            "boolKey" to listOf(mutableStateOf(true)), // a sibling single-provider slot
                        ),
                    ),
                ),
            ),
        )
        @Suppress("UNCHECKED_CAST")
        val holder = decoded.getValue("holderKey")[0] as Map<Any?, Any?>
        @Suppress("UNCHECKED_CAST")
        val scope = holder["ScheduleScreen"] as Map<Any?, Any?>
        @Suppress("UNCHECKED_CAST")
        val slot = scope["collidedKey"] as List<Any?>
        assertEquals(6, slot.size, "nested positional slots must not shift")
        assertEquals(false, (slot[0] as MutableState<*>).value)
        assertEquals("", (slot[1] as MutableState<*>).value)
        assertEquals(listOf(7, 226), slot[2], "SCROLL must survive the non-encodable enum sibling")
        assertNull(slot[3], "non-encodable MutableState<enum> must decode to a bare null")
        assertEquals(false, slot[4])
        assertEquals(false, (slot[5] as MutableState<*>).value)
        @Suppress("UNCHECKED_CAST")
        val boolSlot = scope["boolKey"] as List<Any?>
        assertEquals(true, (boolSlot[0] as MutableState<*>).value, "sibling single-provider slot preserved")
    }

    @Test
    fun navNestedListSaverForm_stillWholeDropsInsideHolderMap() {
        // Guard the other side: a genuine `listSaver` save form (a `List<Page>` of domain objects) that is an
        // element of a nested provider slot must still whole-drop to a bare null (never `[null, null]`, which
        // would crash `listSaver.restore`). The element-wise treatment applies to the provider slot itself,
        // not to a save form one level deeper. Here the nested registry map's `navKey` slot is
        // `[[FakePage, FakePage]]`; its single element is the listSaver form → whole-dropped → `[null]`.
        val decoded = roundTrip(
            mapOf(
                "holderKey" to listOf(
                    mapOf(
                        "DetailScreen" to mapOf(
                            "navKey" to listOf(listOf(FakePage(0), FakePage(1))),
                            "scrollKey" to listOf(listOf(3, 12)),
                        ),
                    ),
                ),
            ),
        )
        @Suppress("UNCHECKED_CAST")
        val scope = (decoded.getValue("holderKey")[0] as Map<Any?, Any?>)["DetailScreen"] as Map<Any?, Any?>
        @Suppress("UNCHECKED_CAST")
        val navSlot = scope["navKey"] as List<Any?>
        assertEquals(1, navSlot.size, "provider-slot length preserved")
        assertNull(navSlot[0], "the listSaver domain-object save-form must still whole-drop to a bare null")
        @Suppress("UNCHECKED_CAST")
        val scrollSlot = scope["scrollKey"] as List<Any?>
        assertEquals(listOf(3, 12), scrollSlot[0], "an encodable scroll sibling in the same registry map survives")
    }

    // ── Set (T_SET) ────────────────────────────────────────────────────────

    @Test
    fun setOfPrimitivesRoundTrips() {
        // A promoted `remember { setOf(...) }` rides autoSaver as a live `Set`, which is not a `List`, so
        // without `T_SET` it would fall to the `else`-drop and reset every reload. `T_SET` must round-trip it
        // back to a `Set` with equal contents.
        val decoded = roundTrip(
            mapOf("ints" to listOf(setOf(10, 20, 30)), "strs" to listOf(setOf("a", "b"))),
        )
        val ints = decoded.getValue("ints")[0]
        assertTrue(ints is Set<*>, "expected a Set, got $ints")
        assertTrue(ints !is List<*>, "must decode to a Set, not a List")
        assertEquals(setOf(10, 20, 30), ints)
        assertEquals(setOf("a", "b"), decoded.getValue("strs")[0])
    }

    @Test
    fun mutableStateOfSetRoundTripsAsReconstructedState() {
        // The autoSaver shape `remember { mutableStateOf(setOf(...)) }` registers a live
        // `MutableState<Set<Int>>`; it must survive as a MutableState carrying an equal Set.
        val decoded = roundTrip(mapOf("sel" to listOf(mutableStateOf(setOf(1, 2, 3)))))
        val restored = decoded.getValue("sel")[0]
        assertTrue(restored is MutableState<*>, "expected a reconstructed MutableState, got $restored")
        assertEquals(setOf(1, 2, 3), restored.value)
    }

    @Test
    fun nestedAndSetOfSetRoundTrips() {
        // A Set nested inside a List, and a Set of Sets (both of leaf elements) round-trip (guards the
        // recursion + insertion-order rebuild via LinkedHashSet).
        val decoded = roundTrip(
            mapOf("k" to listOf(listOf(setOf(1, 2)), setOf(setOf("a"), setOf("b")))),
        )
        val v = decoded.getValue("k")
        assertEquals(listOf(setOf(1, 2)), v[0])
        assertEquals(setOf(setOf("a"), setOf("b")), v[1])
    }

    @Test
    fun nonEncodableSetWholeDropsToNull_preservesSiblingSlot() {
        // A Set with a non-encodable element must whole-drop to a bare null (never a Set of nulls, which would
        // restore as `Set<null>` and blank or crash the first typed read), preserving an encodable sibling
        // positional slot, mirroring the nested-List / MutableState whole-drop discipline.
        val decoded = roundTrip(mapOf("k" to listOf(42, setOf(FakePage(0), FakePage(1)))))
        val v = decoded.getValue("k")
        assertEquals(2, v.size, "positional slots must not shift")
        assertEquals(42, v[0], "encodable sibling slot must survive")
        assertNull(v[1], "the non-encodable Set slot is dropped to a bare null")
    }

    @Test
    fun mutableStateWrappingNonEncodableSetBecomesBareNull() {
        // Guard the MutableState×Set interaction: a MutableState wrapping a non-encodable Set drops to a bare
        // null (like MutableState<enum>), not a live `mutableStateOf(setOf(garbage))`.
        val decoded = roundTrip(mapOf("k" to listOf(mutableStateOf(setOf(FakePage(0))), 7)))
        val v = decoded.getValue("k")
        assertNull(v[0], "MutableState<Set<non-encodable>> must decode to a bare null")
        assertTrue(v[0] !is MutableState<*>, "must NOT be a live MutableState(Set)")
        assertEquals(7, v[1], "sibling positional slot preserved")
    }

    // ── the cursor's bounds + length sanity (and the whole-file drop report) ───────────────────────
    //
    // A state file truncated by a kill mid-save (the loop writes ~3x/s all session) must not walk the reader
    // off the array, and a corrupt declared count must be bounded before allocating: `ArrayList(n)` /
    // `IntArray(n)` for a hostile n is an OutOfMemoryError (jetsam), which no `catch (Throwable)` around
    // decode can help with. The sibling reader (`HotSwanObjCDomainCodec`) follows the same rules.

    @Test
    fun aTruncatedFileIsRefusedByNameNotByRunningOffTheArray() {
        val whole = HotSwanStateCodec.encode(mapOf("scroll" to listOf(listOf(85, 0), "abcdefgh")))
        // Cut the payload short, exactly as a process kill during the save loop's write would.
        val cut = whole.copyOfRange(0, whole.size - 6)
        val failure = assertFailsWith<IllegalStateException>("a truncated file must be REFUSED by name") {
            HotSwanStateCodec.decode(cut)
        }
        assertTrue("truncated or corrupt" in (failure.message ?: ""), failure.message ?: "<none>")
    }

    @Test
    fun anAbsurdDeclaredElementCountIsRefusedBeforeAnythingIsAllocated() {
        // A T_LIST whose declared size is far larger than the bytes that could hold it. Unbounded, this
        // is `ArrayList(n)` for a hostile n; bounded, it is one named refusal and zero allocation.
        val bytes = byteArrayOf(
            0x48, 0x53, 3, // magic 'H','S' + version 3
            0, 0, 0, 1, // one entry
            0, 0, 0, 1, 107, // key "k"
            7, // T_LIST
            0x00, 0x7F, 0x00, 0x00, // declared element count ~8.3M, in a 17-byte file
        )
        val failure = assertFailsWith<IllegalStateException> { HotSwanStateCodec.decode(bytes) }
        assertTrue("truncated or corrupt" in (failure.message ?: ""), failure.message ?: "<none>")
        assertTrue("element(s)" in (failure.message ?: ""), failure.message ?: "<none>")
    }

    @Test
    fun aWellFormedFileIsCompletelyUnaffectedByTheBoundsChecks() {
        // The guard must cost nothing semantically: every shape the codec supports still round-trips.
        val map = mapOf(
            "a" to listOf(mutableStateOf(7), listOf(1, 2, 3), mapOf("x" to 1), setOf(1, 2)),
            "b" to listOf("s", 1L, 2.5, 1.5f, true, 'c', intArrayOf(1, 2), arrayOf("p", "q")),
        )
        val decoded = roundTrip(map)
        assertEquals(setOf("a", "b"), decoded.keys)
        assertEquals(listOf(1, 2, 3), decoded.getValue("a")[1])
        assertEquals("s", decoded.getValue("b")[0])
    }

    @Test
    fun aFileThatCannotBeReadSaysSoOnTheDropChannel() {
        // `readFromFile` must tell "no file" from "the file is corrupt": a total state loss has to produce
        // something the "why did my state reset?" report can render, just as a single dropped leaf does.
        val path = NSTemporaryDirectory().trimEnd('/') + "/hotswan_state_corrupt_${hotSwanNowUnixMs()}.bin"
        assertTrue(HotSwanStateCodec.writeBytesToFile(path, byteArrayOf(9, 9, 9, 9, 9, 9, 9, 9)))
        HotSwanStateCodec.resetDropStats()
        assertNull(HotSwanStateCodec.readFromFile(path), "a corrupt file must restore nothing")
        val summary = assertNotNull(
            HotSwanStateCodec.dropSummary(),
            "losing the WHOLE file must be reported on the same channel a single dropped leaf is",
        )
        assertTrue("ALL saved state dropped" in summary, summary)
        assertTrue(path in summary, "the report must name the file: $summary")
    }

    @Test
    fun anAbsentFileIsNotReportedAsADrop() {
        // A cold launch deliberately deletes the file and a first run never had one: neither is a loss,
        // and reporting them would make the drop channel meaningless.
        HotSwanStateCodec.resetDropStats()
        assertNull(HotSwanStateCodec.readFromFile(NSTemporaryDirectory() + "/hotswan_absent_${hotSwanNowUnixMs()}.bin"))
        assertNull(HotSwanStateCodec.dropSummary(), "an absent file must not be reported as a drop")
    }

    // ── the `T_NULL` drop loss class, end to end ────────────────────────────────────────────────────
    //
    // Proves the loss happens and that the reporting channel carries the fact off the device: this drives a
    // real unencodable value through the codec and follows it to the bytes the host parses. It is in-suite
    // rather than on an app because it is deterministic and needs no simulator session.

    @Test
    fun anUnsaveableSlotReachesTheHostLedgerAndNotJustTheDeviceLog() {
        HotSwanStateCodec.resetDropStats()
        IosReloadHealthRecorder.resetForTest()
        assertEquals(
            """{"containedCount":0,"reloadGeneration":0}""",
            IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot()),
            "arrange: an app whose state all round-trips emits the payload it always did",
        )

        // Induce: a value no `Saver` reduces to the codec's leaf set. `canBeSaved` returns true unconditionally
        // (rejecting there would crash the composition), so the real filter is `encode`'s `else -> T_NULL`,
        // and on the next warm restart that slot comes back as its `init()` default.
        HotSwanStateCodec.encode(mapOf("navKey" to listOf(listOf(FakePage(0)))))
        assertEquals(1, HotSwanStateCodec.dropKindCount(), "arrange: the loss class actually fired")

        // The save loop publishes the codec's level; this is the same call `HotSwanReloadableRoot` makes.
        IosReloadHealthRecorder.recordUnsaveableStateKinds(HotSwanStateCodec.dropKindCount().toLong())

        val json = IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot())
        assertTrue(
            """"unsaveableStateKinds":1""" in json,
            "the host reads THIS — without it the loss would be device-log-only and the reload would print a " +
                "plain success over it: $json",
        )
        // It must not borrow either neighbouring channel: a revert means the screen shows old code and a
        // containment means the body threw. This means neither.
        assertTrue(""""revertedCount"""" !in json, json)
        assertTrue(""""containedCount":0""" in json, json)
    }

    @Test
    fun aSecondUnsaveableKindRaisesTheLevelAndAThirdEncodeOfTheSameOneDoesNot() {
        HotSwanStateCodec.resetDropStats()
        IosReloadHealthRecorder.resetForTest()
        HotSwanStateCodec.encode(mapOf("navKey" to listOf(listOf(FakePage(0)))))
        IosReloadHealthRecorder.recordUnsaveableStateKinds(HotSwanStateCodec.dropKindCount().toLong())
        assertEquals(1L, IosReloadHealthRecorder.snapshot().unsaveableStateKinds)

        // A level, not an event, which keeps this off the ~3×/s flood path. Re-encoding the same unencodable
        // slot must not raise it; a genuinely new kind must.
        repeat(20) { HotSwanStateCodec.encode(mapOf("navKey" to listOf(listOf(FakePage(0))))) }
        IosReloadHealthRecorder.recordUnsaveableStateKinds(HotSwanStateCodec.dropKindCount().toLong())
        assertEquals(
            1L,
            IosReloadHealthRecorder.snapshot().unsaveableStateKinds,
            "20 more encodes of the same slot is still ONE kind — a level that counted encodes would " +
                "re-report on every save tick, which is the 4426-line spam this design avoids",
        )

        HotSwanStateCodec.encode(mapOf("otherKey" to listOf(listOf(FakePage(1)))))
        IosReloadHealthRecorder.recordUnsaveableStateKinds(HotSwanStateCodec.dropKindCount().toLong())
        assertEquals(2L, IosReloadHealthRecorder.snapshot().unsaveableStateKinds, "a second slot IS a second fact")
    }
}