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
import androidx.compose.runtime.currentCompositeKeyHashCode
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * [hotswanStateKey] is the promoted state's saved identity. These pin what the design rests on: the key reads its
 * caller's composite key hash (no group of its own), a restore under another type finds nothing while the same
 * type restores, and a state's type change leaves a same-type sibling its own value (the ordinal).
 */
class HotSwanStateKeyTest {

    private class NoOpApplier : AbstractApplier<Any>(Any()) {
        override fun insertTopDown(index: Int, instance: Any) = Unit
        override fun insertBottomUp(index: Int, instance: Any) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    /** Composes [content] under [registry] once, saves while composed, then disposes; returns the saved map. */
    private fun world(registry: SaveableStateRegistry, content: @Composable () -> Unit): Map<String, List<Any?>> =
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
                        CompositionLocalProvider(LocalSaveableStateRegistry provides registry) { content() }
                    }
                    Snapshot.sendApplyNotifications()
                    yield()
                }
                registry.performSave()
            } finally {
                composition.dispose()
                recomposer.close()
                runner.cancel()
            }
        }

    private fun registry(restored: Map<String, List<Any?>>? = null) = SaveableStateRegistry(restored) { true }

    /** One promoted state: the promoter's shape, `rememberSaveable(fp, key = hotswanStateKey(0, fp))`. */
    @Composable
    private fun Slot(fp: Int, init: () -> MutableState<Any>, report: (Any) -> Unit) {
        val state = rememberSaveable(fp, key = hotswanStateKey(0, fp), init = init)
        report(state.value)
    }

    /** Two promoted states in one function, ordinals 0 and 1. */
    @Composable
    private fun TwoSlots(
        fpA: Int,
        initA: () -> MutableState<Any>,
        fpB: Int,
        initB: () -> MutableState<Any>,
        report: (Any, Any) -> Unit,
    ) {
        val a = rememberSaveable(fpA, key = hotswanStateKey(0, fpA), init = initA)
        val b = rememberSaveable(fpB, key = hotswanStateKey(1, fpB), init = initB)
        report(a.value, b.value)
    }

    // Each world is composed from one lambda literal (here), so every world keys its states under the same composite
    // key hash: a literal per world would open a group keyed by its own source position, and nothing would restore.

    private fun runSlot(
        restored: Map<String, List<Any?>>?,
        fp: Int,
        init: () -> MutableState<Any>,
    ): kotlin.Pair<Any?, Map<String, List<Any?>>> {
        var seen: Any? = null
        val saved = world(registry(restored?.toMap())) { Slot(fp, init) { seen = it } }
        return seen to saved
    }

    private fun runTwoSlots(
        restored: Map<String, List<Any?>>?,
        fpA: Int,
        initA: () -> MutableState<Any>,
        fpB: Int,
        initB: () -> MutableState<Any>,
    ): kotlin.Pair<kotlin.Pair<Any?, Any?>, Map<String, List<Any?>>> {
        var seen: kotlin.Pair<Any?, Any?> = null to null
        val saved = world(registry(restored?.toMap())) {
            TwoSlots(fpA, initA, fpB, initB) { a, b -> seen = a to b }
        }
        return seen to saved
    }

    @Test
    fun theKeyIsTheCallersHashItsOrdinalAndItsType() {
        var direct = 0L
        var key = ""
        var other = ""
        world(registry()) {
            direct = currentCompositeKeyHashCode
            key = hotswanStateKey(3, 42)
            other = hotswanStateKey(3, 43)
        }
        assertEquals(direct.toString(36) + ":3:" + 42.toString(36), key, "no group of its own: the caller's hash")
        assertNotEquals(key, other, "another type is another key")
        assertTrue(':' in key, "never equal to a positional key, which is the bare hash")
    }

    @Test
    fun aRestoreUnderAnotherTypeFindsNothingAndTheSameTypeRestores() {
        val fpInt = 11
        val fpString = 12
        val (_, saved) = runSlot(null, fpInt) { mutableStateOf<Any>(7).also { it.value = 9 } }
        assertEquals(9, runSlot(saved, fpInt) { mutableStateOf<Any>(0) }.first, "the same type restores its value")
        val otherType = runSlot(saved, fpString) { mutableStateOf<Any>("x") }.first
        assertEquals("x", otherType, "another type runs init: the old Int is never handed to a String")
    }

    @Test
    fun oneStatesTypeChangeLeavesItsSameTypeSiblingItsOwnValue() {
        val fpInt = 11
        val fpString = 12
        val (_, saved) = runTwoSlots(null, fpInt, { mutableStateOf<Any>(1) }, fpInt, { mutableStateOf<Any>(2) })
        val (seen, _) =
            runTwoSlots(saved, fpString, { mutableStateOf<Any>("x") }, fpInt, { mutableStateOf<Any>(0) })
        assertEquals("x", seen.first, "the changed state starts fresh")
        assertEquals(2, seen.second, "its sibling keeps its own value, not the changed one's 1")
    }
}
