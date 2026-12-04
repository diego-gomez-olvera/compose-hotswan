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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/**
 * Slot-fidelity fixture: the whole body is a swappable block that re-runs `remember`, to test whether a block
 * swapped in place keeps its `remember` slot across a full-body reload.
 */

/** Reload nudge for [ReloadableGreeting]. */
val interpreterGeneration: MutableState<Int> = mutableStateOf(0)

/** Baseline block: remember + emit "Hello". */
val baselineBlock: @Composable (Sink) -> Unit = { sink ->
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    sink.text = "Hello ${counter.value}"
}

/** Reloaded block with the same remember shape; swapping to it must keep the counter. */
val worldBlock: @Composable (Sink) -> Unit = { sink ->
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    sink.text = "World ${counter.value}"
}

/** The current body, swapped in place to reload. */
var currentBlock: @Composable (Sink) -> Unit = baselineBlock

@Composable
fun ReloadableGreeting(sink: Sink) {
    interpreterGeneration.value // subscribe to the reload nudge
    currentBlock(sink) // invoke the current block; swapping it (+ nudge) reloads the whole body in place
}
