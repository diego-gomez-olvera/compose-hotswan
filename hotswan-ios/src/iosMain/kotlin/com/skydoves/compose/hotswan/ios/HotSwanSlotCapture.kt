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
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup

/**
 * Returns the composition's [CompositionData], a view over the live slot table, so remembered
 * values can be read without reflection on Kotlin/Native.
 *
 * `LocalInspectionTables` is not on the Kotlin/Native classpath (it lives in compose-ui's Android
 * source set), so this reads [currentComposer]'s `compositionData` instead. Walk the result with
 * [walkComposition] after the frame is applied (for example from a `LaunchedEffect`) so the slots
 * are committed.
 */
@Composable
fun rememberCompositionRoot(): CompositionData = currentComposer.compositionData

/** A flat, human-readable dump of every slot value reachable from [data], for the capture report. */
fun walkComposition(data: CompositionData): SlotWalkResult {
    val slots = ArrayList<String>()
    var groupCount = 0
    fun visit(group: CompositionGroup) {
        groupCount++
        for (slot in group.data) {
            if (slot != null) slots.add(describeSlot(slot))
        }
        for (child in group.compositionGroups) visit(child)
    }
    for (root in data.compositionGroups) visit(root)
    return SlotWalkResult(groupCount = groupCount, slots = slots)
}

/** Result of a [walkComposition]: how many groups were visited and a description of each non-null slot. */
class SlotWalkResult(val groupCount: Int, val slots: List<String>) {
    /** Slots whose value looks like restorable/plain-remember state (a `MutableState` or a collection). */
    val stateLikeSlots: List<String> get() = slots.filter { it.startsWith("MutableState") || it.startsWith("List") }
    override fun toString(): String =
        "groups=$groupCount slots=${slots.size} stateLike=${stateLikeSlots.size} :: ${stateLikeSlots.take(24)}"
}

private fun describeSlot(slot: Any): String = when (slot) {
    is androidx.compose.runtime.MutableState<*> -> "MutableState(${slot.value})"
    is List<*> -> "List(${slot.size})"
    is Function<*> -> "Fn:${slot::class.simpleName}"
    else -> slot::class.simpleName ?: "?"
}
