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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.skydoves.compose.hotswan.reload.IosReloadCrashBackstop
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import androidx.savedstate.savedState
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.posix.setenv

/**
 * App-defined domain objects crossing a Kotlin/Native warm restart, through the domain-state ladder.
 *
 * Every test here runs against the real, unmodified [HotSwanStateCodec] and the exact pipeline
 * `HotSwanReloadableRoot` wires:
 *
 * ```
 *  lower() → HotSwanStateCodec.encode → bytes → decode → lift()
 * ```
 *
 * [wall_baseline_listSaverOfDomainObjectsIsLostWithoutTheLadder] is the red-first test: it reproduces the
 * user-visible symptom (a nav backstack whole-drops and the user lands back at the start destination) with
 * the ladder taken out of the pipeline, so every later test is measured against a failure that is known to
 * be real rather than against an assumption.
 */
@OptIn(ExperimentalForeignApi::class)
class HotSwanDomainStateTest {

    // ── the app's own domain types (hotswan knows nothing about them) ─────────────────────────────

    @Serializable
    sealed interface Route

    @Serializable
    data class DetailRoute(val id: Int, val title: String) : Route

    @Serializable
    data object RootRoute : Route

    /** Not `@Serializable`: the shape rung 1 must refuse and rung 2 would need ObjC export for. */
    data class PlainPage(val id: Int)

    /** Generic `@Serializable`: `serializerOrNull()` throws for these rather than returning null. */
    @Serializable
    data class Boxed<T>(val v: T)

    /** Genuinely unreconstructible: it holds a live lambda, and it must stay unrecoverable. */
    class LiveHandle(val onTick: () -> Unit)

    /** `@Serializable` but with identity equality (not a `data class`): two instances carrying the
     *  same id are distinct keys that lower to the same string. */
    @Serializable
    class IdentityRoute(val id: Int)

    /** Not `@Serializable`: only a hand-written serializer + the two-sided registration can carry it. */
    class Handle(val id: Int)

    object HandleSerializer : KSerializer<Handle> {
        override val descriptor: SerialDescriptor =
            PrimitiveSerialDescriptor("probe.Handle", PrimitiveKind.INT)

        override fun serialize(encoder: Encoder, value: Handle) = encoder.encodeInt(value.id)

        override fun deserialize(decoder: Decoder): Handle = Handle(decoder.decodeInt())
    }

    /** The app's own container type, restored by the app's own `listSaver`. */
    class NavigationStack<T>(initial: List<T>) {
        val entries: MutableList<T> = initial.toMutableList()
        override fun toString(): String = "NavigationStack$entries"
    }

    private val routeNavSaver: Saver<NavigationStack<Route>, Any> = listSaver(
        save = { it.entries.toList() },
        restore = { NavigationStack(it) },
    )

    // ── headless Compose driver (same pattern as HotSwanKeyAnchorTest) ────────────────────────────

    private class NoOpApplier : AbstractApplier<Any>(Any()) {
        override fun insertTopDown(index: Int, instance: Any) = Unit
        override fun insertBottomUp(index: Int, instance: Any) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    private var captured: NavigationStack<Route>? = null

    @Suppress("DEPRECATION")
    @Composable
    private fun NavScreen() {
        // An explicit key so this measures the codec and ladder, not composite-key stability (which
        // HotSwanKeyAnchorTest already pins).
        captured = rememberSaveable(saver = routeNavSaver, key = "nav") { NavigationStack(listOf(RootRoute)) }
    }

    private fun drive(registry: SaveableStateRegistry, whileAlive: () -> Unit) = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext)
        val composition = Composition(NoOpApplier(), recomposer)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) {
            recomposer.runRecomposeAndApplyChanges()
        }
        try {
            withContext(clock) {
                composition.setContent {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides registry) { NavScreen() }
                }
                Snapshot.sendApplyNotifications()
                yield()
                whileAlive()
            }
        } finally {
            composition.dispose()
            recomposer.close()
            runner.cancel()
        }
    }

    private fun registry(restored: Map<String, List<Any?>>? = null) =
        SaveableStateRegistry(restored) { HotSwanStateCodec.canBeSaved(it) }

    /** Exactly the pipeline `HotSwanReloadableRoot` wires for restore and save. */
    private fun crossTheImageBoundary(tree: Map<String, List<Any?>>): Map<String, List<Any?>>? =
        HotSwanDomainState.lift(HotSwanStateCodec.decode(HotSwanStateCodec.encode(HotSwanDomainState.lower(tree))))

    /** The same pipeline with the ladder removed. */
    private fun crossWithoutTheLadder(tree: Map<String, List<Any?>>): Map<String, List<Any?>>? =
        HotSwanStateCodec.decode(HotSwanStateCodec.encode(tree))

    /** A brand-new KN world: no discovered codecs, no registrations, no tallies. */
    private fun newImage() {
        HotSwanDomainState.resetStats()
        HotSwanStateCodec.resetDropStats()
    }

    @BeforeTest
    fun setUp() = newImage()

    @AfterTest
    fun tearDown() {
        captured = null
        newImage()
    }

    // ═══ the wall, reproduced ═════════════════════════════════════════════════════════════════════

    @Test
    fun wall_baseline_listSaverOfDomainObjectsIsLostWithoutTheLadder() {
        val worldA = registry()
        var tree: Map<String, List<Any?>> = emptyMap()
        drive(worldA) {
            captured!!.entries.add(DetailRoute(7, "Pikachu"))
            tree = worldA.performSave()
        }
        val restored = crossWithoutTheLadder(tree)

        drive(registry(restored)) {}
        assertEquals(
            listOf<Route>(RootRoute),
            captured!!.entries.toList(),
            "BASELINE (the wall): without the ladder the backstack whole-drops and the user is back " +
                "at the start destination",
        )
        assertNotNull(
            HotSwanStateCodec.dropSummary(),
            "and the codec must at least have reported that whole-drop",
        )
    }

    // ═══ rung 1: `serializerOrNull()`, zero registration on the encode side ══════════════════════

    @Test
    fun rung1_serializableBackstackSurvivesAWarmRestart() {
        val worldA = registry()
        var tree: Map<String, List<Any?>> = emptyMap()
        var originalDetail: Route? = null
        drive(worldA) {
            captured!!.entries.add(DetailRoute(7, "Pikachu"))
            originalDetail = captured!!.entries[1]
            tree = worldA.performSave()
        }
        // The encode side registers nothing: `value::class.serializerOrNull()` finds the serializer through
        // Kotlin/Native's compiler-built associated-object table.
        val bytes = HotSwanStateCodec.encode(HotSwanDomainState.lower(tree))
        assertNull(
            HotSwanStateCodec.dropSummary(),
            "after lowering the production codec must report NO drop; got ${HotSwanStateCodec.dropSummary()}",
        )
        captured = null

        // ── the two-image boundary: only `bytes` crosses. The new image starts empty and is taught by
        // its own startup registrar, exactly as a freshly-dlopen'd reload image would be. ──
        newImage()
        hotSwanRegisterDomainType(DetailRoute.serializer())
        hotSwanRegisterDomainType(RootRoute.serializer())

        val restored = HotSwanDomainState.lift(HotSwanStateCodec.decode(bytes))
        drive(registry(restored)) {}

        assertEquals(
            listOf<Route>(RootRoute, DetailRoute(7, "Pikachu")),
            captured!!.entries.toList(),
            "the user's own listSaver.restore rebuilt the full backstack of domain objects",
        )
        assertNotSame(
            originalDetail,
            captured!!.entries[1],
            "and it is a NEW instance — the old world's object never crosses",
        )
        assertSame(
            RootRoute,
            captured!!.entries[0],
            "a @Serializable data object restores to THIS image's own singleton",
        )
    }

    @Test
    fun rung1_mutableStateOfDomainObjectSurvives() {
        val tree = mapOf("sel" to listOf(mutableStateOf(DetailRoute(5, "x"))))

        assertEquals(
            listOf(null),
            crossWithoutTheLadder(tree)!!["sel"],
            "BASELINE: MutableState<domain> becomes a bare null (never MUTABLE_STATE(null))",
        )

        newImage()
        hotSwanRegisterDomainType(DetailRoute.serializer())
        val restored = crossTheImageBoundary(tree)!!["sel"]!![0]
        assertNull(HotSwanStateCodec.dropSummary(), "no drop after lowering")
        assertTrue(restored is MutableState<*>, "restores as a LIVE MutableState, got $restored")
        assertEquals(DetailRoute(5, "x"), restored.value)
    }

    @Test
    fun rung1_mixedListOfDomainObjectsAndPlainLeavesRoundTrips() {
        val tree = mapOf("stack" to listOf(listOf(DetailRoute(1, "a"), "literal", 7, true, RootRoute)))
        newImage()
        hotSwanRegisterDomainType(DetailRoute.serializer())
        hotSwanRegisterDomainType(RootRoute.serializer())
        val lifted = crossTheImageBoundary(tree)!!
        assertNull(HotSwanStateCodec.dropSummary())
        assertEquals(
            listOf(DetailRoute(1, "a"), "literal", 7, true, RootRoute),
            lifted["stack"]!![0],
            "domain objects, Strings, Ints and Booleans coexist in one save form",
        )
    }

    // ═══ a domain object as a SaveableStateHolder scope key ═══════════════════════════════════════

    /** The exact shape a nav `SaveableStateHolder` produces: `destinationKey → registrySaveMap`. */
    private fun holderTree(): Map<String, List<Any?>> = mapOf(
        "holder" to listOf(
            mapOf<Any?, Any?>(
                DetailRoute(1, "home") to mapOf("scroll" to listOf(3, 44)),
                DetailRoute(2, "detail") to mapOf("scroll" to listOf(9, 12)),
            ),
        ),
    )

    @Test
    fun scopeKey_baseline_objectKeyedDestinationsAreLost_butMustAtLeastBeReported() {
        val decoded = crossWithoutTheLadder(holderTree())
        assertEquals(
            mapOf("holder" to listOf(emptyMap<Any?, Any?>())),
            decoded,
            "BASELINE: every object-keyed save scope is filtered out — BOTH nav destinations lost",
        )
        // The minimum bar: even when the value cannot be carried, the loss must be visible.
        val summary = assertNotNull(
            HotSwanStateCodec.dropSummary(),
            "a scope-key drop that is not reported is the silent loss this item exists to kill",
        )
        assertTrue(
            summary.contains("non-encodable KEY") && summary.contains("DetailRoute"),
            "the report must name the offending KEY type, not just say something was lost: $summary",
        )
        assertTrue(summary.contains("holder"), "and the SLOT PATH it happened at: $summary")
    }

    @Test
    fun scopeKey_domainKeyedDestinationsSurviveWithTheLadder() {
        newImage()
        hotSwanRegisterDomainType(DetailRoute.serializer())
        val lifted = crossTheImageBoundary(holderTree())!!
        assertNull(HotSwanStateCodec.dropSummary(), "no drop after lowering the KEYS")

        @Suppress("UNCHECKED_CAST")
        val scopes = lifted["holder"]!![0] as Map<Any?, Any?>
        assertEquals(2, scopes.size, "both object-keyed scopes survive")
        assertTrue(scopes.keys.contains(DetailRoute(1, "home")), "the domain KEY was rebuilt: ${scopes.keys}")
        assertEquals(
            listOf(9, 12),
            (scopes[DetailRoute(2, "detail")] as Map<*, *>)["scroll"],
            "and each destination kept its own scroll",
        )
    }

    @Test
    fun scopeKey_oneUnliftableDestinationLosesOnlyThatDestination() {
        newImage()
        hotSwanRegisterDomainType(DetailRoute.serializer())
        val bytes = HotSwanStateCodec.encode(HotSwanDomainState.lower(holderTree()))
        // The new image can only rebuild one of the two keys (imagine the other type moved modules).
        newImage()
        HotSwanDomainCodecs.registerSerializable(DetailRoute.serializer())
        val decoded = HotSwanStateCodec.decode(bytes)!!
        // Corrupt the second scope's key so it cannot be lifted, leaving the first intact.
        @Suppress("UNCHECKED_CAST")
        val scopes = decoded["holder"]!![0] as Map<Any?, Any?>
        // The separator is the sentinel's own delimiter char, taken from the wire constant itself
        // so this test can never drift from the format.
        val sep = HotSwanDomainState.SENTINEL.first()
        val unknownType = "${HotSwanDomainState.SENTINEL}$RUNG_SERIALIZER${sep}no.such.Type$sep{}"
        val poisoned = LinkedHashMap<Any?, Any?>()
        scopes.entries.forEachIndexed { i, e ->
            poisoned[if (i == 1) unknownType else e.key] = e.value
        }
        val lifted = HotSwanDomainState.lift(mapOf("holder" to listOf(poisoned)))!!

        @Suppress("UNCHECKED_CAST")
        val out = lifted["holder"]!![0] as Map<Any?, Any?>
        assertEquals(1, out.size, "a multi-scope container loses ONLY the scope it cannot rebuild")
        assertTrue(out.keys.contains(DetailRoute(1, "home")), "the other destination is untouched: ${out.keys}")
    }

    @Test
    fun scopeKey_anUnliftableSiblingInsideADestinationDoesNotCostThatScreenItsScroll() {
        // A nested destination's registry save map holds multi-provider slots. One position failing must
        // null only that position, exactly as the codec's `putProviderSlot` keeps siblings.
        val sep = HotSwanDomainState.SENTINEL.first()
        val unliftable = "${HotSwanDomainState.SENTINEL}$RUNG_SERIALIZER${sep}no.such.Type$sep{}"
        val decoded: Map<String, List<Any?>> = mapOf(
            "holder" to listOf(
                mapOf<Any?, Any?>("home" to mapOf("screen" to listOf(14, unliftable))),
            ),
        )
        val lifted = HotSwanDomainState.lift(decoded)!!

        @Suppress("UNCHECKED_CAST")
        val slot = ((lifted["holder"]!![0] as Map<Any?, Any?>)["home"] as Map<*, *>)["screen"] as List<Any?>
        assertEquals(
            listOf(14, null),
            slot,
            "the scroll survives its un-liftable sibling, and the sibling's position is preserved so " +
                "the remaining slots do not shift",
        )
    }

    // ═══ the floor: everything that falls off the ladder stays graceful and attributed ═══════════

    @Test
    fun floor_typeUnregisteredInTheNewImageDropsTheWholeSlotAndIsReported() {
        val tree = mapOf(
            "mixed" to listOf(42, listOf(DetailRoute(1, "keep"), DetailRoute(2, "keep2"))),
        )
        val bytes = HotSwanStateCodec.encode(HotSwanDomainState.lower(tree))

        // The new image never ran a registrar, so the rung-1 payload cannot be inverted here.
        newImage()
        val lifted = HotSwanDomainState.lift(HotSwanStateCodec.decode(bytes))!!

        assertEquals(42, lifted["mixed"]!![0], "the encodable sibling slot survives, unshifted")
        assertNull(
            lifted["mixed"]!![1],
            "the un-liftable slot becomes a BARE null (never a List with null holes, which would " +
                "rebuild NavigationStack(null) and blank or crash the first typed read)",
        )
        val summary = assertNotNull(
            HotSwanDomainState.refusalSummary(),
            "and the restore-side loss must be reported",
        )
        assertTrue(summary.contains("no registered serializer"), "naming what to fix: $summary")
    }

    @Test
    fun floor_liveHandleKeepsTodaysGracefulAttributedWholeDrop() {
        val tree = mapOf("mixed" to listOf(42, listOf(DetailRoute(1, "keep"), LiveHandle {})))
        val lowered = HotSwanDomainState.lower(tree)
        val lifted = HotSwanDomainState.lift(HotSwanStateCodec.decode(HotSwanStateCodec.encode(lowered)))!!

        assertEquals(42, lifted["mixed"]!![0], "the encodable sibling slot survives")
        assertNull(lifted["mixed"]!![1], "the slot holding an unreconstructible object drops WHOLE")
        assertNotNull(HotSwanStateCodec.dropSummary(), "the codec still reports the drop")
        val why = assertNotNull(
            HotSwanDomainCodecs.refusalSummary(),
            "and the ladder says WHY, per rung — otherwise the developer only learns THAT it was lost",
        )
        assertTrue(why.contains("LiveHandle"), "naming the type: $why")
        assertTrue(why.contains("rung1") && why.contains("rung2"), "and both rungs' reasons: $why")
    }

    @Test
    fun floor_genericSerializableTypeIsRefusedWithoutThrowing() {
        // `serializerOrNull()` throws for a generic type rather than returning null (the edge of runtime
        // serializer discovery), and it must never escape as a crash.
        val lowered = HotSwanDomainState.lowerValue(Boxed(7))
        assertTrue(lowered is Boxed<*>, "a generic @Serializable is left alone, not half-encoded")
        val why = assertNotNull(HotSwanDomainCodecs.refusalSummary())
        // On Kotlin/Native `serializerOrNull()` throws here (it cannot invent the type arguments) rather
        // than returning null, hence the `runCatching` in the ladder.
        assertTrue(why.contains("GENERIC"), "and the refusal names the real reason: $why")
    }

    @Test
    fun floor_plainNonSerializableTypeIsRefusedGracefullyWhenThereIsNoObjCExport() {
        val lowered = HotSwanDomainState.lowerValue(PlainPage(3))
        assertTrue(lowered is PlainPage, "no rung applies in a test executable (no ObjC export)")
        val why = assertNotNull(HotSwanDomainCodecs.refusalSummary())
        assertTrue(why.contains("not @Serializable"), "rung 1's reason: $why")
        assertTrue(why.contains("ObjC export"), "rung 2's reason: $why")
    }

    @Test
    fun floor_aCorruptSentinelDropsItsSlotInsteadOfRestoringGarbage() {
        val lifted = HotSwanDomainState.lift(
            mapOf("k" to listOf("ordinary user string", HotSwanDomainState.SENTINEL + "nonsense")),
        )!!
        assertEquals("ordinary user string", lifted["k"]!![0], "a normal String is never touched")
        assertNull(lifted["k"]!![1], "a malformed sentinel drops its slot rather than guessing")
        assertNotNull(HotSwanDomainState.refusalSummary(), "and says so")
    }

    // ═══ never merge, never shrink: two ways lowering could restore a wrong value ═════════════════

    @Test
    fun floor_twoDistinctKeysThatLowerIdenticallyAreRefusedInsteadOfMerged() {
        // `IdentityRoute` has no `equals` override, so two instances with the same id are distinct keys that
        // `SaveableStateHolderImpl` keeps as separate scopes, and both lower to `{"id":1}`. Merging them
        // would restore destination A holding destination B's state.
        newImage()
        val a = IdentityRoute(1)
        val b = IdentityRoute(1)
        val holder: Map<String, List<Any?>> = mapOf(
            "holder" to listOf(
                mapOf<Any?, Any?>(a to mapOf("scroll" to listOf(1, 2)), b to mapOf("scroll" to listOf(3, 4))),
            ),
        )
        val lowered = HotSwanDomainState.lower(holder)

        @Suppress("UNCHECKED_CAST")
        val scopes = lowered["holder"]!![0] as Map<Any?, Any?>
        assertEquals(2, scopes.size, "the map must NOT have been collapsed to one entry")
        assertTrue(scopes.keys.contains(a) && scopes.keys.contains(b), "it was left for the codec to drop")
        val why = assertNotNull(HotSwanDomainState.refusalSummary(), "and the refusal is reported")
        assertTrue(why.contains("lower to the same form"), why)
    }

    @Test
    fun floor_aSetThatWouldShrinkOnLoweringIsRefused() {
        newImage()
        val set = linkedSetOf<Any?>(IdentityRoute(9), IdentityRoute(9))
        val tree: Map<String, List<Any?>> = mapOf("sel" to listOf(set))
        val lowered = HotSwanDomainState.lower(tree)
        assertSame(set, lowered["sel"]!![0], "a Set that would lose an element is left alone")
        assertNotNull(HotSwanDomainState.refusalSummary(), "and the near-miss is reported")
    }

    @Test
    fun savedStateIsNeverRewrittenAndNeverBlamedOnTheLadder() {
        newImage()
        // A `SavedState` holding a non-encodable value: the codec whole-drops it (T_SAVED_STATE's own rule)
        // and the ladder must not touch it, nor claim the container type is the problem.
        val exotic = savedState(mapOf("bad" to LiveHandle {}))
        val tree: Map<String, List<Any?>> = mapOf("nav3" to listOf(exotic))
        assertSame(exotic, HotSwanDomainState.lower(tree)["nav3"]!![0], "SavedState is passed through")
        val why = HotSwanDomainCodecs.refusalSummary()
        assertTrue(
            why == null || !why.contains("SavedState"),
            "blaming `SavedState` would send the developer after the wrong type: $why",
        )
    }

    @Test
    fun aTwoSidedRegistrationTeachesTheSaveSideToo() {
        // A hand-written serializer for a type `serializerOrNull()` cannot discover: without the
        // KClass the value would never be lowered at all, so the registered decoder would be dead.
        newImage()
        assertTrue(HotSwanDomainState.lowerValue(Handle(7)) is Handle, "not lowerable before registration")
        newImage()
        hotSwanRegisterDomainType(Handle::class, HandleSerializer)
        val lowered = HotSwanDomainState.lowerValue(Handle(7))
        assertTrue(lowered is String, "now it lowers to a sentinel, got $lowered")
        val tree: Map<String, List<Any?>> = mapOf("h" to listOf(Handle(7)))
        assertEquals(7, (crossTheImageBoundary(tree)!!["h"]!![0] as Handle).id, "and it round-trips")
    }

    @Test
    fun aRestoreOnlyLossIsStillReportedByTheUnifiedReport() {
        // The most likely ladder failure in the field: everything saved perfectly, but this image has no
        // registrar for the type. There is no codec drop at all, so it must not fall through the cracks of
        // the "why your state reset" report.
        val line = assertNotNull(
            HotSwanStateDiagnostics.describeStateLoss(
                drift = emptyList(),
                dropSummary = null,
                saveFailure = null,
                domainDetail = "not restorable ['x.Route' has no registered serializer]",
            ),
        )
        assertTrue(line.contains("saved but NOT restored"), line)
        assertTrue(line.contains("no registered serializer"), line)
    }

    @Test
    fun aWholeDroppedSiblingScopeDoesNotCostTheOtherDestinationsTheirState() {
        // The codec may have already whole-dropped one scope of a multi-scope container to T_NULL. The
        // decoded map is then {a→null, b→Map}; it must still classify as a multi-scope container, or one
        // un-liftable scope would reset every other destination.
        val sep = HotSwanDomainState.SENTINEL.first()
        val unliftable = "${HotSwanDomainState.SENTINEL}$RUNG_SERIALIZER${sep}no.such.Type$sep{}"
        val decoded: Map<String, List<Any?>> = mapOf(
            "holder" to listOf(
                mapOf<Any?, Any?>("dropped" to null, unliftable to mapOf("scroll" to listOf(1, 2))),
            ),
        )
        val lifted = HotSwanDomainState.lift(decoded)!!

        @Suppress("UNCHECKED_CAST")
        val scopes = lifted["holder"]!![0] as Map<Any?, Any?>
        assertEquals(setOf<Any?>("dropped"), scopes.keys, "only the un-liftable scope is lost")
    }

    // ═══ invariants the save loop depends on ══════════════════════════════════════════════════════

    @Test
    fun lowerReturnsTheSameTreeWhenNothingNeedsLowering() {
        val tree: Map<String, List<Any?>> = mapOf(
            "scroll" to listOf(listOf(14, 328)),
            "flag" to listOf(true),
            "text" to listOf("hello"),
            "state" to listOf(mutableStateOf(3)),
        )
        assertSame(
            tree,
            HotSwanDomainState.lower(tree),
            "the ~3x/s save loop must allocate NOTHING for a tree with no domain objects",
        )
        assertSame(tree, HotSwanDomainState.lower(tree), "and it must be stable across ticks")
    }

    @Test
    fun liftReturnsTheSameTreeWhenThereIsNothingToLift() {
        val tree: Map<String, List<Any?>> = mapOf("scroll" to listOf(listOf(14, 328)), "text" to listOf("hi"))
        assertSame(tree, HotSwanDomainState.lift(tree))
        assertNull(HotSwanDomainState.lift(null), "no state file ⇒ nothing restored, not a crash")
    }

    @Test
    fun loweringIsIdempotentAcrossTicks() {
        val tree = mapOf("nav" to listOf(listOf(DetailRoute(1, "a"), RootRoute)))
        val first = HotSwanStateCodec.encode(HotSwanDomainState.lower(tree))
        val second = HotSwanStateCodec.encode(HotSwanDomainState.lower(tree))
        assertTrue(
            first.contentEquals(second),
            "an unchanged save tree must encode to identical bytes, or the writer's skip-if-identical " +
                "dedup breaks and every tick rewrites the state file",
        )
    }

    @Test
    fun aRestoredTreeReSavesToIdenticalBytes() {
        // The new image restores, then its own save loop re-emits every key it has not consumed yet.
        // If `lower(lift(x))` were not byte-identical to `x`, every reload would rewrite the state
        // file and the writer's skip-if-identical dedup would never hold.
        newImage()
        hotSwanRegisterDomainType(DetailRoute.serializer())
        hotSwanRegisterDomainType(RootRoute.serializer())
        val tree = mapOf(
            "nav" to listOf(listOf(RootRoute, DetailRoute(7, "Pikachu"))),
            "scroll" to listOf(listOf(14, 328)),
        )
        val first = HotSwanStateCodec.encode(HotSwanDomainState.lower(tree))
        val restored = assertNotNull(HotSwanDomainState.lift(HotSwanStateCodec.decode(first)))
        val second = HotSwanStateCodec.encode(HotSwanDomainState.lower(restored))
        assertTrue(first.contentEquals(second), "lower(lift(x)) must re-encode to the same bytes as x")
    }

    @Test
    fun driftDetectionStillWorksWhenTheRestoredTreeHoldsDomainObjects() {
        // The drift detector diffs the restored tree against the live save tree. Both are in "domain
        // object" space (the restored one is lifted), and non-String keys must simply be skipped rather than
        // throwing or producing phantom drift.
        newImage()
        hotSwanRegisterDomainType(DetailRoute.serializer())
        val restored = assertNotNull(HotSwanDomainState.lift(HotSwanStateCodec.decode(
            HotSwanStateCodec.encode(HotSwanDomainState.lower(holderTree())),
        )))
        assertEquals(
            emptyList(),
            HotSwanStateDiagnostics.detectDrift(restored, restored),
            "an unchanged tree of domain-keyed scopes must report no drift",
        )
        assertTrue(
            HotSwanStateDiagnostics.shapeOf(DetailRoute(1, "a")).startsWith("T:"),
            "and a domain object has a stable shape fingerprint",
        )
    }

    @Test
    fun theSaveLoopStillContainsAThrowingSaver() {
        // The root passes `{ encode(lower(it)) }` into this guarded step; a consumer `Saver` that
        // throws must still be contained and retried, never cancel the sole writer of the state file.
        val attempt = attemptPeriodicSave(
            performSave = { throw IllegalStateException("consumer Saver blew up") },
            encode = { HotSwanStateCodec.encode(HotSwanDomainState.lower(it)) },
        )
        assertNull(attempt.saved)
        val failure = assertNotNull(attempt.failure)
        assertTrue(failure.contains("performSave()"), failure)
    }

    @Test
    fun serialNameCollisionKeepsTheFirstRegistrationInsteadOfRestoringTheWrongType() {
        newImage()
        hotSwanRegisterDomainType(DetailRoute.serializer())
        val idsAfterFirst = HotSwanDomainCodecs.registeredIds()
        // Registering the same serializer again is a no-op, not a collision.
        hotSwanRegisterDomainType(DetailRoute.serializer())
        assertEquals(idsAfterFirst, HotSwanDomainCodecs.registeredIds())
        // And the id space is per-rung, so an ObjC stem can never shadow a serialName.
        assertTrue(
            HotSwanDomainCodecs.registeredIds().all { it.startsWith("$RUNG_SERIALIZER|") },
            "${HotSwanDomainCodecs.registeredIds()}",
        )
    }

    @Test
    fun hotswanRememberNowRegistersDomainObjectsForSave() {
        // The gate `hotswanRemember` uses: without the ladder, a plain `remember { DomainObject() }` would
        // be refused here and reset on every reload.
        newImage()
        assertTrue(HotSwanDomainState.isExactlyLowerable(DetailRoute(1, "a")), "a @Serializable domain object")
        assertTrue(HotSwanDomainState.isExactlyLowerable(listOf(DetailRoute(1, "a"))), "and a list of them")
        assertTrue(!HotSwanDomainState.isExactlyLowerable(LiveHandle {}), "but never a live handle")
        assertTrue(!HotSwanDomainState.isExactlyLowerable(PlainPage(1)), "and never an inexact rebuild")
        assertTrue(!HotSwanDomainState.isExactlyLowerable(42), "a plain leaf is not the ladder's business")
        assertNull(
            HotSwanDomainCodecs.refusalSummary(),
            "and the pre-gate must stay QUIET: a refused plain-remember value is a compile-time " +
                "promotion decision, not a save-side loss to report",
        )
    }

    // ═══ the wiring: the real HotSwanReloadableRoot, the real state file ════════════════════════
    //
    // Everything above tests `lower`/`lift` directly, which would still pass if the root had never been
    // wired to them. These two close that gap from both sides.

    @Test
    fun wiring_theRealRootRestoresADomainBackstackFromTheStateFile() {
        val fm = NSFileManager.defaultManager
        val dir = NSTemporaryDirectory().trimEnd('/') + "/hotswan-domain-" +
            NSUUID.UUID().UUIDString.replace("-", "")
        fm.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null)
        val stateFile = "$dir/hotswan_state.bin"
        // This root stands in for a warm-restart root: the cold-launch reset has already happened in this
        // process, so the seeded file survives composition (see HotSwanColdLaunchTest).
        setenv(HOTSWAN_COLD_LAUNCH_LATCH, "1", 1)
        val portFile = hotSwanPortFilePath()
        val portFileExistedBefore = fm.fileExistsAtPath(portFile)
        try {
            // ── image A writes the file through the expression the root's save loop uses ──
            val worldA = registry()
            var tree: Map<String, List<Any?>> = emptyMap()
            drive(worldA) {
                captured!!.entries.add(DetailRoute(42, "Snorlax"))
                tree = worldA.performSave()
            }
            assertTrue(
                HotSwanStateCodec.writeBytesToFile(
                    stateFile,
                    HotSwanStateCodec.encode(HotSwanDomainState.lower(tree)),
                ),
                "precondition: the lowered snapshot reaches disk",
            )
            captured = null

            // ── image B: a brand-new world, taught only by its own startup registrar ──
            newImage()
            hotSwanRegisterDomainType(DetailRoute.serializer())
            hotSwanRegisterDomainType(RootRoute.serializer())

            // The real root. No yield()/sendApplyNotifications: draining the effects would bind the reload
            // socket from a test process (the invariant HotSwanColdLaunchTest documents). Everything under
            // test is synchronous: the restore happens in the root's `remember`.
            runBlocking {
                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(coroutineContext)
                val composition = Composition(NoOpApplier(), recomposer)
                val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) {
                    recomposer.runRecomposeAndApplyChanges()
                }
                try {
                    withContext(clock) {
                        composition.setContent {
                            HotSwanReloadableRoot(stateFilePath = stateFile) { NavScreen() }
                        }
                    }
                } finally {
                    composition.dispose()
                    recomposer.close()
                    runner.cancel()
                }
            }

            assertEquals(
                listOf<Route>(RootRoute, DetailRoute(42, "Snorlax")),
                captured!!.entries.toList(),
                "END TO END: the real root read the real state file and the user's own listSaver got " +
                    "its domain objects back — the symptom this guards against is landing back at " +
                    "the start destination",
            )
            assertEquals(
                portFileExistedBefore,
                fm.fileExistsAtPath(portFile),
                "and the root's LaunchedEffect must NEVER run here: it would bind a reload socket",
            )
        } finally {
            fm.removeItemAtPath(dir, null)
            IosReloadCrashBackstop.resetForTest()
        }
    }

    @Test
    fun wiring_theSaveExpressionTheRootUsesProducesLiftableBytes() {
        val worldA = registry()
        var attempt: PeriodicSaveAttempt? = null
        drive(worldA) {
            captured!!.entries.add(DetailRoute(3, "Eevee"))
            // Verbatim the call `HotSwanReloadableRoot`'s periodic loop makes.
            attempt = attemptPeriodicSave(worldA::performSave) {
                HotSwanStateCodec.encode(HotSwanDomainState.lower(it))
            }
        }
        val tick = assertNotNull(attempt, "the guarded save step must have run")
        val bytes = assertNotNull(tick.encoded, "the tick must have produced bytes")
        assertNull(tick.failure, "and it must not have thrown")

        newImage()
        hotSwanRegisterDomainType(DetailRoute.serializer())
        hotSwanRegisterDomainType(RootRoute.serializer())
        captured = null
        drive(registry(HotSwanDomainState.lift(HotSwanStateCodec.decode(bytes)))) {}
        assertEquals(
            listOf<Route>(RootRoute, DetailRoute(3, "Eevee")),
            captured!!.entries.toList(),
            "the bytes the root's own save expression produces are exactly the bytes its own restore " +
                "expression can lift",
        )
    }

    // ═══ cost at the 300 ms save cadence ═════════════════════════════════════════════════════════

    @Test
    fun cost_loweringAndEncodingAtTheSaveCadenceIsCheap() {
        newImage()
        // A deliberately heavy tree: a 12-entry backstack of domain objects plus ordinary state.
        val backstack = (1..12).map { DetailRoute(it, "screen-$it") }
        val tree: Map<String, List<Any?>> = mapOf(
            "nav" to listOf(backstack),
            "scroll" to listOf(listOf(14, 328)),
            "query" to listOf("pikachu"),
            "sel" to listOf(mutableStateOf(DetailRoute(9, "selected"))),
        )
        // Warm the per-class discovery cache exactly as the first save tick would.
        HotSwanStateCodec.encode(HotSwanDomainState.lower(tree))

        val ticks = 100
        val elapsed = kotlin.time.measureTime {
            repeat(ticks) { HotSwanStateCodec.encode(HotSwanDomainState.lower(tree)) }
        }
        val perTickMicros = elapsed.inWholeMicroseconds.toDouble() / ticks

        // The control: a tree with no domain objects must not pay for the ladder at all (the `isEncodable`
        // fast path returns the same instances and nothing is serialized).
        val plain: Map<String, List<Any?>> = mapOf(
            "scroll" to listOf(listOf(14, 328)),
            "query" to listOf("pikachu"),
        )
        HotSwanStateCodec.encode(HotSwanDomainState.lower(plain))
        val plainElapsed = kotlin.time.measureTime {
            repeat(ticks) { HotSwanStateCodec.encode(HotSwanDomainState.lower(plain)) }
        }
        val plainPerTickMicros = plainElapsed.inWholeMicroseconds.toDouble() / ticks
        println(
            "HOTSWAN-COST lower+encode: 12-route backstack = $perTickMicros us/tick, " +
                "no-domain-object control = $plainPerTickMicros us/tick (cadence = 300000 us)",
        )
        assertTrue(
            perTickMicros < 20_000.0,
            "one save tick must stay far below the 300 ms cadence; measured $perTickMicros us",
        )
    }
}
