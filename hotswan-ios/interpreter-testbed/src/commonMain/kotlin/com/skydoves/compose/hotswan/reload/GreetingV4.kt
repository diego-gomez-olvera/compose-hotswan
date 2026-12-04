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

// `@Reloadable` ships in `:interpreter-runtime-compose` (same package).

/** The funKey for [GreetingV4], baked by the compiler into the generated `blockFor` / `rememberComposableLambda` calls. */
val GREETINGV4_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.GreetingV4", "com.skydoves.compose.hotswan.reload.Sink")

/**
 * A plain `@Reloadable` composable that the compiler pass transforms into the shape [GreetingV3] spells out:
 * the body becomes the baseline of `HotSwanBlocks.blockFor(GREETINGV4_KEY, …)` inside
 * `rememberComposableLambda(GREETINGV4_KEY, …)`, so an installed op-stream reloads it with its `remember`
 * preserved. `Sink` is unstable, so the body re-runs whenever its caller recomposes.
 */
@Reloadable
@Composable
fun GreetingV4(sink: Sink) {
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    sink.text = "Hello ${counter.value}"
}
