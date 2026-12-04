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
 * Per-key reload isolation fixture.
 *
 * Two independent `@Reloadable @Composable`s ([IsoA] and [IsoB]), each a plain reloadable body that first
 * bumps its sink's [Sink.recomposeCount], so the count rises every time its baseline block runs (the
 * interpreted reload block bumps the same counter in `runOps`, so an installed reload counts too).
 * `PerKeyReloadTest` installs a reload for only [IsoA]'s key and checks that [IsoA] recomposed while [IsoB]'s
 * count is unchanged, which holds only with the per-key generation (`HotSwanBlocks.genFor`); a single global
 * generation would recompose both.
 */

/** funKey for `IsoA(Sink)`. */
val ISO_A_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.IsoA", "com.skydoves.compose.hotswan.reload.Sink")

/** funKey for `IsoB(Sink)`; distinct from [ISO_A_KEY], so their per-key generations are independent. */
val ISO_B_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.IsoB", "com.skydoves.compose.hotswan.reload.Sink")

@Reloadable
@Composable
fun IsoA(sink: Sink) {
    sink.recomposeCount++ // the baseline block ran, so count the recompose
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    sink.text = "A ${counter.value}"
}

@Reloadable
@Composable
fun IsoB(sink: Sink) {
    sink.recomposeCount++
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    sink.text = "B ${counter.value}"
}
