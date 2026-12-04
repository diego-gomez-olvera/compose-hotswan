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

// `HotSwanBlocks` (the registry-driven adapter runtime) ships in `:interpreter-runtime-compose`. This file
// holds the hand-written fixture that exercises it: `GreetingV3` (the shape the compiler generates for a
// reloadable @Composable) and its compiled baseline. Same package, so no import is needed.

const val GREETINGV3_KEY: Int = 0x6A2D

/** The compiled baseline body (lowered), a stable top-level singleton: the form the pass captures. */
val baselineGreetingV3: (Any?, Composer, Int) -> Any? = { p1, c, _ ->
    val sink = p1 as Sink
    val existing = c.rememberedValue()
    @Suppress("UNCHECKED_CAST")
    val counter =
        if (existing === Composer.Empty) {
            mutableStateOf(0).also { c.updateRememberedValue(it) }
        } else {
            existing as MutableState<Int>
        }
    sink.counter = counter
    sink.text = "Hello ${counter.value}"
}

/** The generated shape, written by hand: a registry-driven reloadable @Composable. */
@Composable
fun GreetingV3(sink: Sink) {
    interpreterGeneration.value // reload nudge
    // Gate side channel: record the live composition handle for this key so HotSwanBlocks can read the
    // settled slot-key shape at install and settle (structure-neutral: a plain call and property read, no slot).
    HotSwanBlocks.recordCompositionData(GREETINGV3_KEY, currentComposer.compositionData)
    val block = HotSwanBlocks.blockFor(GREETINGV3_KEY, baselineGreetingV3)
    rememberComposableLambda(GREETINGV3_KEY, tracked = true, block)(sink, currentComposer, 0)
}
