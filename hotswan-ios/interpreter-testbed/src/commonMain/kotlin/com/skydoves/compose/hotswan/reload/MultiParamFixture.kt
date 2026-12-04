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
 * Multi-parameter `@Reloadable @Composable` fixture.
 *
 * [TwoArg] has two value parameters ([Sink] and [String]). `ReloadableAdapterInjector` extracts a baseline
 * lambda `(a1, a2, Composer, Int) -> Any?` that remaps both parameters (`p1 -> a1 as Sink`,
 * `p2 -> a2 as String`) plus the local `$composer` and `$changed`, so nothing outer is captured (which keeps
 * the baseline a stable singleton and avoids an infinite recompose loop), and calls the 2-arg
 * `ComposableLambda.invoke(p1, p2, c, changed)` overload.
 *
 * The baseline uses both parameters (`"$label ${counter.value}"`), so its correct render ("Hi 0") shows the
 * pass bound `a1`/`a2` to the right source parameters. `MultiParamTest` then reloads it via an installed
 * op-stream (arity 2) and checks that the `remember` slot is preserved.
 */

/** funKey for `TwoArg(Sink, String)`: fqName plus both value-parameter type fqns, identical to `composableFunKey`. */
val TWOARG_KEY: Int =
    hotswanFunKey(
        "com.skydoves.compose.hotswan.reload.TwoArg",
        "com.skydoves.compose.hotswan.reload.Sink",
        "kotlin.String",
    )

@Reloadable
@Composable
fun TwoArg(sink: Sink, label: String) {
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    sink.text = "$label ${counter.value}"
}
