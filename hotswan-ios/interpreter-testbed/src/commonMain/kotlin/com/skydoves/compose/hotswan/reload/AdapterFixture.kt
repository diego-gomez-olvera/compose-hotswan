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
@file:OptIn(InternalComposeApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.internal.rememberComposableLambda
import androidx.compose.runtime.mutableStateOf

/**
 * The ComposableLambda `update` mechanism, by hand: the reloaded body is the `_block` of a remembered,
 * fixed-key `ComposableLambdaImpl`, so swapping `_block` and nudging re-runs the new body in the same group and
 * its `remember` (written here as the low-level `c.cache` form) keeps its slot. Swapping a plain block variable
 * instead resets slots ([SlotFidelityTest]).
 */

const val M1_FIXED_KEY: Int = 0x5EED

private fun render(prefix: String): (Any?, Composer, Int) -> Any? = { p1, c, _ ->
    val sink = p1 as Sink
    // What `remember {}` compiles to: read the slot, create on first pass, reuse afterwards.
    val existing = c.rememberedValue()
    @Suppress("UNCHECKED_CAST")
    val counter =
        if (existing === Composer.Empty) {
            mutableStateOf(0).also { c.updateRememberedValue(it) }
        } else {
            existing as MutableState<Int>
        }
    sink.counter = counter
    sink.text = "$prefix ${counter.value}"
}

/** Baseline lowered body. */
val m1BaselineBlockN: (Any?, Composer, Int) -> Any? = render("Hello")

/** Reloaded lowered body; swapping to it must keep the counter. */
val m1WorldBlockN: (Any?, Composer, Int) -> Any? = render("World")

/** The current lowered body, swapped in place to reload. */
var m1CurrentBlockN: (Any?, Composer, Int) -> Any? = m1BaselineBlockN

@Composable
fun ReloadableGreetingV2(sink: Sink) {
    interpreterGeneration.value // subscribe to the reload nudge
    // Stable ComposableLambdaImpl(M1_FIXED_KEY); update() swaps its _block when m1CurrentBlockN changes.
    val lambda = rememberComposableLambda(M1_FIXED_KEY, tracked = true, block = m1CurrentBlockN)
    lambda(sink, currentComposer, 0)
}
