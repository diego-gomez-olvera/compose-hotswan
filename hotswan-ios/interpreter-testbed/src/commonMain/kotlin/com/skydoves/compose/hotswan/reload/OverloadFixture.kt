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
 * Overloaded-`@Composable` funKey fixture.
 *
 * Two `@Reloadable` `@Composable`s share the fully qualified name `OverloadedReloadable` but differ in their
 * single value-parameter type ([Sink] vs [Box]). Hashing only `fqName` would give both the same registry key
 * and Compose group key, so a reload for one would cross-wire into the other. With the signature-based
 * [hotswanFunKey], the compiler ([ReloadableAdapterInjector] via `composableFunKey`) bakes distinct keys and
 * the two reload independently (see `OverloadKeyTest`).
 */

/** A second unstable (mutable) sink-like type, so the `(Box)` overload is non-skippable like the `(Sink)` one. */
class Box {
    var text: String = ""
    var counter: MutableState<Int>? = null
}

/** funKey for `OverloadedReloadable(Sink)`: fqName plus the `Sink` parameter type. */
val OVERLOAD_SINK_KEY: Int =
    hotswanFunKey(
        "com.skydoves.compose.hotswan.reload.OverloadedReloadable",
        "com.skydoves.compose.hotswan.reload.Sink",
    )

/** funKey for `OverloadedReloadable(Box)`: fqName plus the `Box` parameter type; distinct from [OVERLOAD_SINK_KEY]. */
val OVERLOAD_BOX_KEY: Int =
    hotswanFunKey(
        "com.skydoves.compose.hotswan.reload.OverloadedReloadable",
        "com.skydoves.compose.hotswan.reload.Box",
    )

@Reloadable
@Composable
fun OverloadedReloadable(sink: Sink) {
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    sink.text = "SinkHello ${counter.value}"
}

@Reloadable
@Composable
fun OverloadedReloadable(box: Box) {
    val counter = remember { mutableStateOf(0) }
    box.counter = counter
    box.text = "BoxHello ${counter.value}"
}
