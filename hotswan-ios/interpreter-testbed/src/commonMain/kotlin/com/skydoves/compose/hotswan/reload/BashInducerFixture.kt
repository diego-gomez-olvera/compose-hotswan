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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/**
 * Inducer fixture: the only testbed composable with two own slots.
 *
 * The shape gate's keep-with-reset arm fires only when the reloaded body's slot shape moves and then
 * re-converges, that is, some slot past the divergence has the same type on both sides and so may never have
 * been written. Every other fixture (such as `IsoA`) has a single `remember`, so there is no slot after a
 * divergence and that case is unreachable.
 *
 * This one remembers a `MutableState` and then a `Sink`, so a reload that retypes the first slot to a
 * `String` while keeping a `Sink` in the second produces `[…, String, Sink]` against a baseline of
 * `[…, MutableState, Sink]`, the shape `onlyAReConvergingSlotCanHaveBeenAdopted` pins as `needsBash`, here
 * reached through a real composition rather than a hand-built [CompositionShape].
 */
@Reloadable
@Composable
fun BashProbe(sink: Sink) {
    val counter = remember { mutableStateOf(0) }
    val tail = remember { Sink() }
    sink.counter = counter
    sink.text = "probe ${counter.value}${tail.text}"
}

/** funKey for `BashProbe(Sink)`. */
val BASH_PROBE_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.BashProbe", "com.skydoves.compose.hotswan.reload.Sink")
